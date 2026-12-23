package com.tomatolive.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class GeoUtilsTest {

    @Test
    void haversineReturnsZeroForSamePoint() {
        double distance = GeoUtils.haversineKm(17.385, 78.4867, 17.385, 78.4867);
        assertThat(distance).isCloseTo(0.0, within(1e-6));
    }

    @Test
    void haversineCalculatesReasonableDistanceInHyderabad() {
        // Charminar (17.3616, 78.4747) to HITEC City (17.4435, 78.3772) ~ 13.8 km
        double distance = GeoUtils.haversineKm(17.3616, 78.4747, 17.4435, 78.3772);
        assertThat(distance).isBetween(13.0, 15.0);
    }
}
