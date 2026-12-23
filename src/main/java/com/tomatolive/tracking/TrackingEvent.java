package com.tomatolive.tracking;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.order.OrderStatus;

import java.time.Instant;

/**
 * Standard SSE tracking payload sent to customers on GET /api/orders/{id}/track.
 */
public record TrackingEvent(
        @JsonProperty("order_id") String orderId,
        @JsonProperty("order_status") OrderStatus orderStatus,
        RiderInfo rider,
        @JsonProperty("eta_minutes") Integer etaMinutes,
        @JsonProperty("distance_km") Double distanceKm,
        @JsonProperty("updated_at") Instant updatedAt
) {
    public record RiderInfo(
            String id,
            Double lat,
            Double lng
    ) {
    }
}
