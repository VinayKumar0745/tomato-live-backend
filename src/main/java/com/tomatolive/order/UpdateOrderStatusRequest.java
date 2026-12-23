package com.tomatolive.order;

import jakarta.validation.constraints.NotNull;

public record UpdateOrderStatusRequest(
        @NotNull(message = "Target status is required")
        OrderStatus status
) {
}
