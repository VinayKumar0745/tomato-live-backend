package com.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.order.OrderStatus;

public record SupportAskResponse(
        String answer,
        @JsonProperty("order_id") String orderId,
        @JsonProperty("delay_reason") DelayReason delayReason,
        @JsonProperty("order_status") OrderStatus orderStatus
) {
}
