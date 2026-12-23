package com.tomatolive.location;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
class LocationServiceRedisIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("app.location.offline-threshold-seconds", () -> "2");
    }

    @Autowired
    private LocationService locationService;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @BeforeEach
    void flushRedis() {
        stringRedisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    @Test
    void insertsGeoCoordinatesRefreshesTtlAndSortsNearbyRiders() {
        // Restaurant at (17.3850, 78.4867)
        // rider-far ~ 5.5 km away
        locationService.updateLocation("rider-far", 17.4300, 78.5100);
        // rider-near ~ 0.6 km away
        locationService.updateLocation("rider-near", 17.3900, 78.4900);

        assertThat(locationService.isOnline("rider-near")).isTrue();
        assertThat(locationService.isOnline("rider-far")).isTrue();

        Optional<RiderLocationMetadata> meta = locationService.getLatestLocation("rider-near");
        assertThat(meta).isPresent();
        assertThat(meta.get().lat()).isEqualTo(17.3900);

        List<NearbyRider> nearby = locationService.findNearbyOnlineRiders(17.3850, 78.4867, 10.0);
        assertThat(nearby).hasSize(2);
        assertThat(nearby.get(0).riderId()).isEqualTo("rider-near");
        assertThat(nearby.get(1).riderId()).isEqualTo("rider-far");
        assertThat(nearby.get(0).distanceKm()).isLessThan(nearby.get(1).distanceKm());
    }

    @Test
    void excludesOfflineRidersAfterTtlExpiresAndSupportsRepeatedUpdates() throws InterruptedException {
        locationService.updateLocation("rider-1", 17.3850, 78.4867);
        locationService.updateLocation("rider-2", 17.3860, 78.4870);

        // Wait 1.2s, refresh only rider-1, then wait another 1.2s so rider-2 expires (>2s) while rider-1 stays online
        Thread.sleep(1200);
        locationService.updateLocation("rider-1", 17.3870, 78.4880);
        Thread.sleep(1200);

        assertThat(locationService.isOnline("rider-1")).isTrue();
        assertThat(locationService.isOnline("rider-2")).isFalse();

        List<NearbyRider> nearby = locationService.findNearbyOnlineRiders(17.3850, 78.4867, 5.0);
        assertThat(nearby).extracting(NearbyRider::riderId).containsExactly("rider-1");
        assertThat(nearby.get(0).lat()).isBetween(17.3869, 17.3871);
    }
}
