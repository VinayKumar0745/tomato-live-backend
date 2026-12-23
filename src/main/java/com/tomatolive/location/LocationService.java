package com.tomatolive.location;

import com.tomatolive.config.AppProperties;
import com.tomatolive.tracking.TrackingPublisher;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Manages high-frequency rider GPS coordinates in Redis GEO and 60-second online TTL keys.
 */
@Service
public class LocationService {

    public static final String RIDERS_GEO_KEY = "riders:geo";
    public static final String ONLINE_KEY_PREFIX = "rider:online:";
    public static final String META_KEY_PREFIX = "rider:meta:";

    private final StringRedisTemplate stringRedisTemplate;
    private final TrackingPublisher trackingPublisher;
    private final int offlineThresholdSeconds;

    public LocationService(
            StringRedisTemplate stringRedisTemplate,
            TrackingPublisher trackingPublisher,
            AppProperties properties
    ) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.trackingPublisher = trackingPublisher;
        this.offlineThresholdSeconds = properties.location().offlineThresholdSeconds();
    }

    /**
     * Records rider coordinates in Redis GEO (lng, lat) and refreshes the 60s online TTL key.
     */
    public Instant updateLocation(String riderId, double lat, double lng) {
        Instant now = Instant.now();
        stringRedisTemplate.opsForGeo().add(RIDERS_GEO_KEY, new Point(lng, lat), riderId);

        Duration ttl = Duration.ofSeconds(offlineThresholdSeconds);
        stringRedisTemplate.opsForValue().set(ONLINE_KEY_PREFIX + riderId, "1", ttl);

        String metaKey = META_KEY_PREFIX + riderId;
        stringRedisTemplate.opsForHash().putAll(metaKey, Map.of(
                "lat", Double.toString(lat),
                "lng", Double.toString(lng),
                "updatedAt", now.toString()
        ));
        stringRedisTemplate.expire(metaKey, Duration.ofHours(24));
        trackingPublisher.publishRiderLocation(riderId);
        return now;
    }

    public boolean isOnline(String riderId) {
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(ONLINE_KEY_PREFIX + riderId));
    }

    public Optional<RiderLocationMetadata> getLatestLocation(String riderId) {
        Map<Object, Object> entries = stringRedisTemplate.opsForHash().entries(META_KEY_PREFIX + riderId);
        if (entries.isEmpty() || !entries.containsKey("lat") || !entries.containsKey("lng")) {
            return Optional.empty();
        }
        double lat = Double.parseDouble(entries.get("lat").toString());
        double lng = Double.parseDouble(entries.get("lng").toString());
        Instant updatedAt = Instant.parse(entries.get("updatedAt").toString());
        return Optional.of(new RiderLocationMetadata(lat, lng, updatedAt));
    }

    /**
     * Searches Redis GEO for riders within radiusKm, filtering out expired (offline) riders.
     */
    public List<NearbyRider> findNearbyOnlineRiders(double lat, double lng, double radiusKm) {
        GeoResults<RedisGeoCommands.GeoLocation<String>> results = stringRedisTemplate.opsForGeo().search(
                RIDERS_GEO_KEY,
                GeoReference.fromCoordinate(lng, lat),
                new Distance(radiusKm, Metrics.KILOMETERS),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                        .includeDistance()
                        .includeCoordinates()
                        .sortAscending()
        );

        if (results == null) {
            return List.of();
        }

        List<NearbyRider> nearby = new ArrayList<>();
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : results) {
            String riderId = result.getContent().getName();
            if (!isOnline(riderId)) {
                continue;
            }
            Point point = result.getContent().getPoint();
            double distanceKm = result.getDistance() != null ? result.getDistance().getValue() : 0.0;
            double riderLng = point != null ? point.getX() : 0.0;
            double riderLat = point != null ? point.getY() : 0.0;
            nearby.add(new NearbyRider(riderId, distanceKm, riderLat, riderLng));
        }
        return nearby;
    }
}
