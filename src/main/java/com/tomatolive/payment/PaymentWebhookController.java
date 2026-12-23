package com.tomatolive.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.common.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "HMAC-SHA256 verified payment webhook endpoint")
public class PaymentWebhookController {

    private final WebhookSignatureService signatureService;
    private final PaymentWebhookService webhookService;
    private final ObjectMapper objectMapper;

    public PaymentWebhookController(
            WebhookSignatureService signatureService,
            PaymentWebhookService webhookService,
            ObjectMapper objectMapper
    ) {
        this.signatureService = signatureService;
        this.webhookService = webhookService;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Receive payment.succeeded webhook verified by X-Signature HMAC-SHA256")
    public ResponseEntity<WebhookAckResponse> handleWebhook(
            @RequestHeader(value = "X-Signature", required = false) String signatureHeader,
            @RequestBody(required = false) byte[] rawBody
    ) {
        signatureService.verify(signatureHeader, rawBody);

        PaymentWebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, PaymentWebhookPayload.class);
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD", "Malformed webhook JSON payload");
        }

        if (payload == null
                || payload.id() == null || payload.id().isBlank()
                || payload.type() == null || payload.type().isBlank()
                || payload.data() == null
                || payload.data().orderId() == null || payload.data().orderId().isBlank()
                || payload.data().amount() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD",
                    "Webhook payload missing required fields (id, type, data.order_id, data.amount)");
        }

        return ResponseEntity.ok(webhookService.processWebhook(payload));
    }
}
