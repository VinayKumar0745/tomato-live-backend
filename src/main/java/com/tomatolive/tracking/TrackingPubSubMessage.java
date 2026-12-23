package com.tomatolive.tracking;

public record TrackingPubSubMessage(
        String type,
        String orderId,
        String riderId
) {
    public static final String TYPE_ORDER_UPDATED = "ORDER_UPDATED";
    public static final String TYPE_RIDER_LOCATION = "RIDER_LOCATION";
}
