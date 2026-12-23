package com.tomatolive.support;

import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.location.RiderLocationMetadata;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderStatusHistory;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.tracking.EtaService;

import java.time.Instant;
import java.util.List;

/**
 * Immutable, verified database + Redis snapshot for a single customer-owned order.
 */
public record SupportOrderContext(
        Order order,
        Restaurant restaurant,
        List<OrderStatusHistory> history,
        RiderAssignment assignment,
        RiderLocationMetadata riderLocation,
        EtaService.EtaResult eta,
        Instant evaluatedAt
) {
}
