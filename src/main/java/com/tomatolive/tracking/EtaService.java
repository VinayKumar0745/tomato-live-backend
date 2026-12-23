package com.tomatolive.tracking;

import com.tomatolive.common.GeoUtils;
import com.tomatolive.config.AppProperties;
import com.tomatolive.location.RiderLocationMetadata;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.restaurant.Restaurant;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;

/**
 * Calculates dynamic delivery ETA and distance using Haversine distance and configurable city speed.
 * Never fabricates ETA or distance when rider coordinates are missing or stale.
 */
@Service
public class EtaService {

    private final double averageSpeedKmh;
    private final int prepTimeMinutes;
    private final int staleLocationSeconds;

    public EtaService(AppProperties properties) {
        AppProperties.Eta eta = properties.eta();
        this.averageSpeedKmh = eta != null && eta.averageSpeedKmh() > 0 ? eta.averageSpeedKmh() : 25.0;
        this.prepTimeMinutes = eta != null ? eta.prepTimeMinutes() : 10;
        this.staleLocationSeconds = eta != null && eta.staleLocationSeconds() > 0 ? eta.staleLocationSeconds() : 60;
    }

    public record EtaResult(Integer etaMinutes, Double distanceKm) {
    }

    public EtaResult calculateEta(Order order, Restaurant restaurant, RiderLocationMetadata riderLoc, Instant now) {
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            return new EtaResult(0, 0.0);
        }

        if (riderLoc == null || riderLoc.updatedAt() == null) {
            return new EtaResult(null, null);
        }

        long ageSeconds = Duration.between(riderLoc.updatedAt(), now).getSeconds();
        if (ageSeconds > staleLocationSeconds) {
            return new EtaResult(null, null);
        }

        double distanceKm;
        int extraPrepMinutes = 0;

        if (order.getStatus() == OrderStatus.PICKED_UP) {
            distanceKm = GeoUtils.haversineKm(
                    riderLoc.lat(), riderLoc.lng(),
                    order.getDeliveryLat(), order.getDeliveryLng()
            );
        } else {
            double toRestaurant = GeoUtils.haversineKm(
                    riderLoc.lat(), riderLoc.lng(),
                    restaurant.getLat(), restaurant.getLng()
            );
            double toCustomer = GeoUtils.haversineKm(
                    restaurant.getLat(), restaurant.getLng(),
                    order.getDeliveryLat(), order.getDeliveryLng()
            );
            distanceKm = toRestaurant + toCustomer;
            if (order.getStatus() == OrderStatus.PLACED || order.getStatus() == OrderStatus.ACCEPTED) {
                extraPrepMinutes = prepTimeMinutes;
            }
        }

        double travelMinutes = (distanceKm / averageSpeedKmh) * 60.0;
        int etaMinutes = Math.max(1, (int) Math.ceil(travelMinutes + extraPrepMinutes));
        double roundedDistance = BigDecimal.valueOf(distanceKm).setScale(2, RoundingMode.HALF_UP).doubleValue();

        return new EtaResult(etaMinutes, roundedDistance);
    }
}
