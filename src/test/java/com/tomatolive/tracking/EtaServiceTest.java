package com.tomatolive.tracking;

import com.tomatolive.config.AppProperties;
import com.tomatolive.location.RiderLocationMetadata;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.restaurant.Restaurant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class EtaServiceTest {

    private EtaService etaService;
    private Restaurant restaurant;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("secret-key-at-least-32-bytes-long-1234", 60_000),
                new AppProperties.Payment("whsec_test", 300),
                new AppProperties.Eval(false),
                new AppProperties.Dispatch(5.0, 15.0, 30, 5),
                new AppProperties.Location(60),
                new AppProperties.Eta(25.0, 10, 60),
                new AppProperties.Ai("", "")
        );
        etaService = new EtaService(props);
        restaurant = new Restaurant("rest-1", "owner-1", "Kitchen", 17.3850, 78.4867);
    }

    @Test
    void calculatesEtaAndDistanceForPickedUpOrder() {
        Order order = new Order("ord-1", "c-1", "rest-1", "k1", "h1",
                new BigDecimal("300.00"), 17.4435, 78.3772);
        order.setStatus(OrderStatus.PICKED_UP);

        Instant now = Instant.now();
        RiderLocationMetadata riderLoc = new RiderLocationMetadata(17.3850, 78.4867, now.minusSeconds(5));

        EtaService.EtaResult result = etaService.calculateEta(order, restaurant, riderLoc, now);
        assertThat(result.distanceKm()).isBetween(12.0, 15.0);
        assertThat(result.etaMinutes()).isBetween(28, 38);
    }

    @Test
    void returnsNullWhenCoordinatesAreMissingOrStale() {
        Order order = new Order("ord-2", "c-1", "rest-1", "k2", "h2",
                new BigDecimal("300.00"), 17.4000, 78.5000);
        order.setStatus(OrderStatus.READY);

        Instant now = Instant.now();
        assertThat(etaService.calculateEta(order, restaurant, null, now))
                .isEqualTo(new EtaService.EtaResult(null, null));

        RiderLocationMetadata stale = new RiderLocationMetadata(17.3850, 78.4867, now.minusSeconds(120));
        assertThat(etaService.calculateEta(order, restaurant, stale, now))
                .isEqualTo(new EtaService.EtaResult(null, null));
    }

    @Test
    void returnsZeroForTerminalOrders() {
        Order order = new Order("ord-3", "c-1", "rest-1", "k3", "h3",
                new BigDecimal("300.00"), 17.4000, 78.5000);
        order.setStatus(OrderStatus.DELIVERED);

        assertThat(etaService.calculateEta(order, restaurant, null, Instant.now()))
                .isEqualTo(new EtaService.EtaResult(0, 0.0));
    }
}
