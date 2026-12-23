package com.tomatolive.order;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record OrderResponse(
        String id,
        String customerId,
        String restaurantId,
        List<OrderItemResponse> items,
        BigDecimal totalAmount,
        PaymentStatus paymentStatus,
        OrderStatus status,
        double deliveryLat,
        double deliveryLng,
        Instant createdAt,
        Instant updatedAt,
        List<OrderStatusHistoryResponse> statusHistory
) {
    public record OrderItemResponse(
            String id,
            String itemName,
            int quantity,
            BigDecimal unitPrice
    ) {
        public static OrderItemResponse from(OrderItem item) {
            return new OrderItemResponse(item.getId(), item.getItemName(), item.getQuantity(), item.getUnitPrice());
        }
    }

    public record OrderStatusHistoryResponse(
            OrderStatus fromStatus,
            OrderStatus toStatus,
            String changedBy,
            Instant changedAt
    ) {
        public static OrderStatusHistoryResponse from(OrderStatusHistory h) {
            return new OrderStatusHistoryResponse(h.getFromStatus(), h.getToStatus(), h.getChangedBy(), h.getChangedAt());
        }
    }

    public static OrderResponse from(Order order, List<OrderItem> items, List<OrderStatusHistory> history) {
        return new OrderResponse(
                order.getId(),
                order.getCustomerId(),
                order.getRestaurantId(),
                items.stream().map(OrderItemResponse::from).toList(),
                order.getTotalAmount(),
                order.getPaymentStatus(),
                order.getStatus(),
                order.getDeliveryLat(),
                order.getDeliveryLng(),
                order.getCreatedAt(),
                order.getUpdatedAt(),
                history.stream().map(OrderStatusHistoryResponse::from).toList()
        );
    }
}
