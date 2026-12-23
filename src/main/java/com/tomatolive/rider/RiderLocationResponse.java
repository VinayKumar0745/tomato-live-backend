package com.tomatolive.rider;

import java.time.Instant;

public record RiderLocationResponse(
        String riderId,
        double lat,
        double lng,
        boolean online,
        Instant updatedAt
) {
}
