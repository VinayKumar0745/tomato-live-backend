package com.tomatolive.support;

import com.tomatolive.common.ApiException;
import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.dispatch.RiderAssignmentRepository;
import com.tomatolive.location.LocationService;
import com.tomatolive.location.RiderLocationMetadata;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.order.OrderStatusHistory;
import com.tomatolive.order.OrderStatusHistoryRepository;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.restaurant.RestaurantRepository;
import com.tomatolive.tracking.EtaService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Read-only database and Redis tools for customer support grounding.
 */
@Service
@Transactional(readOnly = true)
public class SupportToolsService {

    private final OrderRepository orderRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderAssignmentRepository assignmentRepository;
    private final LocationService locationService;
    private final EtaService etaService;

    public SupportToolsService(
            OrderRepository orderRepository,
            OrderStatusHistoryRepository historyRepository,
            RestaurantRepository restaurantRepository,
            RiderAssignmentRepository assignmentRepository,
            LocationService locationService,
            EtaService etaService
    ) {
        this.orderRepository = orderRepository;
        this.historyRepository = historyRepository;
        this.restaurantRepository = restaurantRepository;
        this.assignmentRepository = assignmentRepository;
        this.locationService = locationService;
        this.etaService = etaService;
    }

    public Order getOrderDetails(String orderId, String customerId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
        if (!order.getCustomerId().equals(customerId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You are not authorized to access this order");
        }
        return order;
    }

    public OrderStatus getOrderStatus(String orderId, String customerId) {
        return getOrderDetails(orderId, customerId).getStatus();
    }

    public Optional<RiderLocationMetadata> getRiderLocation(String riderId) {
        return riderId == null ? Optional.empty() : locationService.getLatestLocation(riderId);
    }

    public EtaService.EtaResult calculateOrderETA(
            Order order, Restaurant restaurant, RiderLocationMetadata riderLoc, Instant now
    ) {
        if (restaurant == null) {
            return new EtaService.EtaResult(null, null);
        }
        return etaService.calculateEta(order, restaurant, riderLoc, now);
    }

    public SupportOrderContext buildContext(String orderId, String customerId) {
        Instant now = Instant.now();
        Order order = getOrderDetails(orderId, customerId);
        Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        List<OrderStatusHistory> history = historyRepository.findByOrderIdOrderByChangedAtAsc(orderId);
        RiderAssignment assignment = assignmentRepository.findByOrderId(orderId).orElse(null);
        RiderLocationMetadata riderLoc = assignment != null
                ? getRiderLocation(assignment.getRiderId()).orElse(null)
                : null;
        EtaService.EtaResult eta = calculateOrderETA(order, restaurant, riderLoc, now);

        return new SupportOrderContext(order, restaurant, history, assignment, riderLoc, eta, now);
    }
}
