package com.tomatolive.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Strongly-typed application configuration bound from {@code app.*} in application.yml.
 */
@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Jwt jwt,
        Payment payment,
        Eval eval,
        Dispatch dispatch,
        Location location,
        Eta eta,
        Ai ai
) {
    public record Jwt(String secret, long expirationMs) {}

    public record Payment(String webhookSecret, long toleranceSeconds) {}

    public record Eval(boolean hooksEnabled) {}

    public record Dispatch(double searchRadiusKm, double maxRadiusKm, int offerTtlSeconds, int maxRetries) {}

    public record Location(int offlineThresholdSeconds) {}

    public record Eta(double averageSpeedKmh, int prepTimeMinutes, int staleLocationSeconds) {}

    public record Ai(String apiKey, String model) {}
}
