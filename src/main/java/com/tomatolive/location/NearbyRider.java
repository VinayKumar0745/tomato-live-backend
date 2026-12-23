package com.tomatolive.location;

public record NearbyRider(
        String riderId,
        double distanceKm,
        double lat,
        double lng
) {
}
