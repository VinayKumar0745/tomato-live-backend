package com.tomatolive.payment;

import com.tomatolive.common.ApiException;
import com.tomatolive.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Verifies Stripe-style X-Signature headers: {@code t=<unix_seconds>,v1=<hex_hmac_sha256>}.
 * Uses constant-time comparison via {@link MessageDigest#isEqual(byte[], byte[])} and rejects replay windows.
 */
@Service
public class WebhookSignatureService {

    private static final String HMAC_SHA256 = "HmacSHA256";

    private final byte[] secretBytes;
    private final long toleranceSeconds;

    public WebhookSignatureService(AppProperties properties) {
        String secret = properties.payment().webhookSecret();
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("APP_PAYMENT_WEBHOOK_SECRET must be configured");
        }
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = properties.payment().toleranceSeconds();
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Missing X-Signature header");
        }
        if (rawBody == null || rawBody.length == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "Empty webhook request body");
        }

        String timestampStr = null;
        String providedV1 = null;

        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                timestampStr = trimmed.substring(2).trim();
            } else if (trimmed.startsWith("v1=")) {
                providedV1 = trimmed.substring(3).trim();
            }
        }

        if (timestampStr == null || timestampStr.isEmpty() || providedV1 == null || providedV1.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Malformed X-Signature header");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException ex) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Invalid signature timestamp");
        }

        long now = Instant.now().getEpochSecond();
        if (now - timestamp > toleranceSeconds || timestamp - now > toleranceSeconds) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "SIGNATURE_EXPIRED",
                    "Webhook signature timestamp is outside the allowed tolerance window");
        }

        String expectedHex = computeHmacHex(timestampStr, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = providedV1.toLowerCase().getBytes(StandardCharsets.UTF_8);

        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    public String computeHmacHex(String timestampStr, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secretBytes, HMAC_SHA256));
            mac.update((timestampStr + ".").getBytes(StandardCharsets.UTF_8));
            byte[] digest = mac.doFinal(rawBody);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Unable to compute HMAC-SHA256", ex);
        }
    }
}
