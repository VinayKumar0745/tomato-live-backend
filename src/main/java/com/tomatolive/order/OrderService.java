package com.tomatolive.order;

import com.tomatolive.auth.AuthUserPrincipal;
import com.tomatolive.common.ApiException;
import com.tomatolive.dispatch.AssignmentStatus;
import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.dispatch.RiderAssignmentRepository;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.restaurant.RestaurantRepository;
import com.tomatolive.rider.RiderRepository;
import com.tomatolive.tracking.TrackingPublisher;
import com.tomatolive.user.Role;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final DispatchOutboxRepository outboxRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderAssignmentRepository assignmentRepository;
    private final RiderRepository riderRepository;
    private final TrackingPublisher trackingPublisher;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public OrderService(
            OrderRepository orderRepository,
            OrderItemRepository orderItemRepository,
            OrderStatusHistoryRepository historyRepository,
            DispatchOutboxRepository outboxRepository,
            RestaurantRepository restaurantRepository,
            RiderAssignmentRepository assignmentRepository,
            RiderRepository riderRepository,
            TrackingPublisher trackingPublisher,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate transactionTemplate
    ) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.historyRepository = historyRepository;
        this.outboxRepository = outboxRepository;
        this.restaurantRepository = restaurantRepository;
        this.assignmentRepository = assignmentRepository;
        this.riderRepository = riderRepository;
        this.trackingPublisher = trackingPublisher;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
    }

    public record CreateOrderResult(OrderResponse order, boolean created) {
    }

    public CreateOrderResult createOrder(String customerId, String idempotencyKey, CreateOrderRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "MISSING_IDEMPOTENCY_KEY",
                    "Idempotency-Key header must not be blank");
        }
        String trimmedKey = idempotencyKey.trim();
        String requestHash = computeRequestHash(request);

        Optional<Order> existing = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, trimmedKey);
        if (existing.isPresent()) {
            return new CreateOrderResult(verifyAndBuildReplay(existing.get(), requestHash), false);
        }

        try {
            OrderResponse created = transactionTemplate.execute(status ->
                    createOrderInTransaction(customerId, trimmedKey, requestHash, request));
            return new CreateOrderResult(created, true);
        } catch (DataIntegrityViolationException ex) {
            // Concurrent request inserted the same (customer_id, idempotency_key) first
            Order committed = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, trimmedKey)
                    .orElseThrow(() -> ex);
            return new CreateOrderResult(verifyAndBuildReplay(committed, requestHash), false);
        }
    }

    private OrderResponse createOrderInTransaction(
            String customerId,
            String idempotencyKey,
            String requestHash,
            CreateOrderRequest request
    ) {
        if (!restaurantRepository.existsById(request.restaurantId())) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND",
                    "Restaurant not found: " + request.restaurantId());
        }

        BigDecimal totalAmount = request.items().stream()
                .map(item -> item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);

        String orderId = UUID.randomUUID().toString();
        Order order = new Order(
                orderId,
                customerId,
                request.restaurantId(),
                idempotencyKey,
                requestHash,
                totalAmount,
                request.deliveryLat(),
                request.deliveryLng()
        );
        Order savedOrder = orderRepository.saveAndFlush(order);

        List<OrderItem> items = request.items().stream()
                .map(i -> new OrderItem(
                        savedOrder.getId(),
                        i.itemName().trim(),
                        i.quantity(),
                        i.unitPrice().setScale(2, RoundingMode.HALF_UP)))
                .toList();
        List<OrderItem> savedItems = orderItemRepository.saveAll(items);

        OrderStatusHistory initialHistory = new OrderStatusHistory(
                savedOrder.getId(),
                null,
                OrderStatus.PLACED,
                customerId
        );
        OrderStatusHistory savedHistory = historyRepository.save(initialHistory);

        return OrderResponse.from(savedOrder, savedItems, List.of(savedHistory));
    }

    private OrderResponse verifyAndBuildReplay(Order existing, String requestHash) {
        if (!existing.getRequestHash().equals(requestHash)) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                    "Idempotency-Key was already used with a different request payload");
        }
        return buildOrderResponse(existing);
    }

    @Transactional
    public OrderResponse updateStatus(String orderId, AuthUserPrincipal actor, OrderStatus targetStatus) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        OrderStatus current = order.getStatus();
        validateTransitionAndPermissions(order, current, targetStatus, actor);

        order.setStatus(targetStatus);
        Order saved = orderRepository.save(order);

        historyRepository.save(new OrderStatusHistory(order.getId(), current, targetStatus, actor.getUserId()));

        if (targetStatus == OrderStatus.READY) {
            Restaurant restaurant = restaurantRepository.findById(order.getRestaurantId())
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found"));
            String payload = String.format(
                    "{\"orderId\":\"%s\",\"restaurantLat\":%s,\"restaurantLng\":%s}",
                    order.getId(), restaurant.getLat(), restaurant.getLng());
            outboxRepository.save(new DispatchOutbox(order.getId(), "ORDER_READY", payload));
        } else if (targetStatus == OrderStatus.DELIVERED || targetStatus == OrderStatus.CANCELLED) {
            assignmentRepository.findByOrderId(order.getId()).ifPresent(assignment -> {
                if (assignment.getStatus() == AssignmentStatus.ASSIGNED) {
                    assignment.setStatus(targetStatus == OrderStatus.DELIVERED
                            ? AssignmentStatus.COMPLETED
                            : AssignmentStatus.CANCELLED);
                    assignment.setCompletedAt(java.time.Instant.now());
                    assignmentRepository.save(assignment);
                    riderRepository.decrementActiveAssignments(assignment.getRiderId());
                }
            });
        }

        trackingPublisher.publishOrderUpdatedAfterCommit(saved.getId());
        return buildOrderResponse(saved);
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(String orderId, AuthUserPrincipal actor) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

        enforceReadPermission(order, actor);
        return buildOrderResponse(order);
    }

    private void validateTransitionAndPermissions(
            Order order,
            OrderStatus current,
            OrderStatus target,
            AuthUserPrincipal actor
    ) {
        if (current == target) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_STATUS_TRANSITION",
                    "Order is already in status " + current);
        }

        switch (target) {
            case ACCEPTED -> {
                if (current != OrderStatus.PLACED) {
                    throw invalidTransition(current, target);
                }
                requireRestaurantOwnerOrAdmin(order.getRestaurantId(), actor);
                if (order.getPaymentStatus() != PaymentStatus.PAID) {
                    throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_REQUIRED",
                            "Order cannot be accepted before payment succeeds");
                }
            }
            case READY -> {
                if (current != OrderStatus.ACCEPTED) {
                    throw invalidTransition(current, target);
                }
                requireRestaurantOwnerOrAdmin(order.getRestaurantId(), actor);
            }
            case PICKED_UP -> {
                if (current != OrderStatus.READY) {
                    throw invalidTransition(current, target);
                }
                requireAssignedRiderOrAdmin(order.getId(), actor);
            }
            case DELIVERED -> {
                if (current != OrderStatus.PICKED_UP) {
                    throw invalidTransition(current, target);
                }
                requireAssignedRiderOrAdmin(order.getId(), actor);
            }
            case CANCELLED -> {
                if (current == OrderStatus.PICKED_UP || current == OrderStatus.DELIVERED || current == OrderStatus.CANCELLED) {
                    throw invalidTransition(current, target);
                }
                requireCancelPermission(order, actor);
            }
            case PLACED -> throw invalidTransition(current, target);
        }
    }

    private void enforceReadPermission(Order order, AuthUserPrincipal actor) {
        Role role = actor.getRole();
        if (role == Role.ADMIN) {
            return;
        }
        if (role == Role.CUSTOMER && order.getCustomerId().equals(actor.getUserId())) {
            return;
        }
        if (role == Role.RESTAURANT && isRestaurantOwner(order.getRestaurantId(), actor.getUserId())) {
            return;
        }
        if (role == Role.RIDER && isAssignedRider(order.getId(), actor.getUserId())) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You are not authorized to access this order");
    }

    private void requireRestaurantOwnerOrAdmin(String restaurantId, AuthUserPrincipal actor) {
        if (actor.getRole() == Role.ADMIN) {
            return;
        }
        if (actor.getRole() == Role.RESTAURANT && isRestaurantOwner(restaurantId, actor.getUserId())) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "Only the owning restaurant or an admin can perform this transition");
    }

    private void requireAssignedRiderOrAdmin(String orderId, AuthUserPrincipal actor) {
        if (actor.getRole() == Role.ADMIN) {
            return;
        }
        if (actor.getRole() == Role.RIDER && isAssignedRider(orderId, actor.getUserId())) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "Only the assigned rider or an admin can perform this transition");
    }

    private void requireCancelPermission(Order order, AuthUserPrincipal actor) {
        if (actor.getRole() == Role.ADMIN) {
            return;
        }
        if (actor.getRole() == Role.CUSTOMER && order.getCustomerId().equals(actor.getUserId())) {
            return;
        }
        if (actor.getRole() == Role.RESTAURANT && isRestaurantOwner(order.getRestaurantId(), actor.getUserId())) {
            return;
        }
        throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                "You are not authorized to cancel this order");
    }

    private boolean isRestaurantOwner(String restaurantId, String userId) {
        return restaurantRepository.findById(restaurantId)
                .map(r -> r.getOwnerUserId().equals(userId))
                .orElse(false);
    }

    private boolean isAssignedRider(String orderId, String userId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_assignments ra JOIN riders r ON ra.rider_id = r.id " +
                        "WHERE ra.order_id = ? AND r.user_id = ?",
                Integer.class,
                orderId,
                userId
        );
        return count != null && count > 0;
    }

    private ApiException invalidTransition(OrderStatus from, OrderStatus to) {
        return new ApiException(HttpStatus.CONFLICT, "INVALID_STATUS_TRANSITION",
                "Cannot transition order from " + from + " to " + to);
    }

    private OrderResponse buildOrderResponse(Order order) {
        List<OrderItem> items = orderItemRepository.findByOrderId(order.getId());
        List<OrderStatusHistory> history = historyRepository.findByOrderIdOrderByChangedAtAsc(order.getId());
        return OrderResponse.from(order, items, history);
    }

    private String computeRequestHash(CreateOrderRequest request) {
        StringBuilder sb = new StringBuilder();
        sb.append(request.restaurantId()).append('|')
                .append(request.deliveryLat()).append('|')
                .append(request.deliveryLng());
        for (CreateOrderRequest.OrderItemRequest item : request.items()) {
            sb.append('|').append(item.itemName().trim())
                    .append(':').append(item.quantity())
                    .append(':').append(item.unitPrice().stripTrailingZeros().toPlainString());
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
