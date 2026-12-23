package com.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record SupportAskRequest(
        @NotBlank(message = "order_id is required")
        @JsonProperty("order_id")
        String orderId,

        @NotBlank(message = "question is required")
        @Size(max = 500, message = "question must be at most 500 characters")
        String question
) {
}
