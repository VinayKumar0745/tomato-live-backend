package com.tomatolive.payment;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;

public record PaymentWebhookPayload(
        String id,
        String type,
        WebhookData data
) {
    public record WebhookData(
            @JsonProperty("order_id") String orderId,
            BigDecimal amount
    ) {
    }
}
