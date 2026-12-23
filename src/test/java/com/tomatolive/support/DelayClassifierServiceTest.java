package com.tomatolive.support;

import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.order.OrderStatusHistory;
import com.tomatolive.order.PaymentStatus;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.tracking.EtaService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DelayClassifierServiceTest {

    private final DelayClassifierService classifier = new DelayClassifierService();
    private final Restaurant restaurant = new Restaurant("rest-1", "u1", "Kitchen", 17.385, 78.4867);

    private void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @Test
    void classifiesPaymentRestaurantAssignmentAndTravelDelays() throws Exception {
        Instant now = Instant.now();

        // 1. Payment delay (PLACED + PENDING > 5m)
        Order payOrder = new Order("o1", "c1", "rest-1", "k1", "h1", new BigDecimal("100.00"), 17.4, 78.5);
        setField(payOrder, "createdAt", now.minusSeconds(600));
        assertThat(classifier.classify(new SupportOrderContext(
                payOrder, restaurant, List.of(), null, null, null, now)))
                .isEqualTo(DelayReason.PAYMENT_DELAY);

        // 2. Restaurant prep delay (ACCEPTED > 20m)
        Order prepOrder = new Order("o2", "c1", "rest-1", "k2", "h2", new BigDecimal("100.00"), 17.4, 78.5);
        prepOrder.setPaymentStatus(PaymentStatus.PAID);
        prepOrder.setStatus(OrderStatus.ACCEPTED);
        OrderStatusHistory accHist = new OrderStatusHistory("o2", OrderStatus.PLACED, OrderStatus.ACCEPTED, "u1");
        setField(accHist, "changedAt", now.minusSeconds(1500));
        assertThat(classifier.classify(new SupportOrderContext(
                prepOrder, restaurant, List.of(accHist), null, null, null, now)))
                .isEqualTo(DelayReason.RESTAURANT_PREPARATION_DELAY);

        // 3. Rider assignment delay (READY unassigned > 5m)
        Order readyOrder = new Order("o3", "c1", "rest-1", "k3", "h3", new BigDecimal("100.00"), 17.4, 78.5);
        readyOrder.setStatus(OrderStatus.READY);
        OrderStatusHistory readyHist = new OrderStatusHistory("o3", OrderStatus.ACCEPTED, OrderStatus.READY, "u1");
        setField(readyHist, "changedAt", now.minusSeconds(420));
        assertThat(classifier.classify(new SupportOrderContext(
                readyOrder, restaurant, List.of(readyHist), null, null, null, now)))
                .isEqualTo(DelayReason.RIDER_ASSIGNMENT_DELAY);

        // 4. Rider travel delay (PICKED_UP > 30m)
        Order travelOrder = new Order("o4", "c1", "rest-1", "k4", "h4", new BigDecimal("100.00"), 17.4, 78.5);
        travelOrder.setStatus(OrderStatus.PICKED_UP);
        OrderStatusHistory pickHist = new OrderStatusHistory("o4", OrderStatus.READY, OrderStatus.PICKED_UP, "r1");
        setField(pickHist, "changedAt", now.minusSeconds(2100));
        assertThat(classifier.classify(new SupportOrderContext(
                travelOrder, restaurant, List.of(pickHist), new RiderAssignment("o4", "r1"), null,
                new EtaService.EtaResult(10, 2.0), now)))
                .isEqualTo(DelayReason.RIDER_TRAVEL_DELAY);
    }

    @Test
    void returnsUnknownWhenTimingEvidenceIsMissingAndNoneForNormalOrders() {
        Instant now = Instant.now();

        Order missingHist = new Order("o5", "c1", "rest-1", "k5", "h5", new BigDecimal("100.00"), 17.4, 78.5);
        missingHist.setStatus(OrderStatus.ACCEPTED);
        assertThat(classifier.classify(new SupportOrderContext(
                missingHist, restaurant, List.of(), null, null, null, now)))
                .isEqualTo(DelayReason.UNKNOWN);

        Order delivered = new Order("o6", "c1", "rest-1", "k6", "h6", new BigDecimal("100.00"), 17.4, 78.5);
        delivered.setStatus(OrderStatus.DELIVERED);
        assertThat(classifier.classify(new SupportOrderContext(
                delivered, restaurant, List.of(), null, null, null, now)))
                .isEqualTo(DelayReason.NONE);
    }
}
