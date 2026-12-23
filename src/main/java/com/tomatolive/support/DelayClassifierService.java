package com.tomatolive.support;

import com.tomatolive.order.Order;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.order.OrderStatusHistory;
import com.tomatolive.order.PaymentStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Deterministic operational delay classifier based strictly on verified DB timestamps and state.
 * Never fabricates a delay reason when supporting evidence is missing.
 */
@Service
public class DelayClassifierService {

    private static final long PAYMENT_DELAY_MINUTES = 5;
    private static final long RESTAURANT_PREP_DELAY_MINUTES = 20;
    private static final long RIDER_ASSIGNMENT_DELAY_MINUTES = 5;
    private static final long RIDER_TRAVEL_DELAY_MINUTES = 30;

    public DelayReason classify(SupportOrderContext ctx) {
        Order order = ctx.order();
        Instant now = ctx.evaluatedAt();
        OrderStatus status = order.getStatus();

        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return DelayReason.NONE;
        }

        if (status == OrderStatus.PLACED && order.getPaymentStatus() != PaymentStatus.PAID) {
            if (order.getCreatedAt() == null) {
                return DelayReason.UNKNOWN;
            }
            long minutes = Duration.between(order.getCreatedAt(), now).toMinutes();
            return minutes >= PAYMENT_DELAY_MINUTES ? DelayReason.PAYMENT_DELAY : DelayReason.NONE;
        }

        if (status == OrderStatus.ACCEPTED) {
            Optional<Instant> acceptedAt = findStatusTimestamp(ctx, OrderStatus.ACCEPTED);
            if (acceptedAt.isEmpty()) {
                return DelayReason.UNKNOWN;
            }
            long minutes = Duration.between(acceptedAt.get(), now).toMinutes();
            return minutes >= RESTAURANT_PREP_DELAY_MINUTES ? DelayReason.RESTAURANT_PREPARATION_DELAY : DelayReason.NONE;
        }

        if (status == OrderStatus.READY) {
            if (ctx.assignment() != null) {
                return DelayReason.NONE;
            }
            Optional<Instant> readyAt = findStatusTimestamp(ctx, OrderStatus.READY);
            if (readyAt.isEmpty()) {
                return DelayReason.UNKNOWN;
            }
            long minutes = Duration.between(readyAt.get(), now).toMinutes();
            return minutes >= RIDER_ASSIGNMENT_DELAY_MINUTES ? DelayReason.RIDER_ASSIGNMENT_DELAY : DelayReason.NONE;
        }

        if (status == OrderStatus.PICKED_UP) {
            Optional<Instant> pickedUpAt = findStatusTimestamp(ctx, OrderStatus.PICKED_UP);
            if (pickedUpAt.isEmpty()) {
                return DelayReason.UNKNOWN;
            }
            long minutes = Duration.between(pickedUpAt.get(), now).toMinutes();
            boolean longEta = ctx.eta() != null && ctx.eta().etaMinutes() != null
                    && ctx.eta().etaMinutes() > RIDER_TRAVEL_DELAY_MINUTES;
            return (minutes >= RIDER_TRAVEL_DELAY_MINUTES || longEta)
                    ? DelayReason.RIDER_TRAVEL_DELAY
                    : DelayReason.NONE;
        }

        return DelayReason.UNKNOWN;
    }

    private Optional<Instant> findStatusTimestamp(SupportOrderContext ctx, OrderStatus status) {
        if (ctx.history() == null) {
            return Optional.empty();
        }
        return ctx.history().stream()
                .filter(h -> h.getToStatus() == status && h.getChangedAt() != null)
                .map(OrderStatusHistory::getChangedAt)
                .reduce((first, second) -> second);
    }
}
