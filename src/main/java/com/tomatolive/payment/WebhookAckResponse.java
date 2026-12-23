package com.tomatolive.payment;

public record WebhookAckResponse(
        boolean received,
        String eventId,
        String status
) {
}
