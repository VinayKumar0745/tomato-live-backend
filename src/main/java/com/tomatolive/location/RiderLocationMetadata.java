package com.tomatolive.location;

import java.time.Instant;

public record RiderLocationMetadata(
        double lat,
        double lng,
        Instant updatedAt
) {
}
