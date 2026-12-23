package com.tomatolive.support;

import com.tomatolive.order.Order;
import com.tomatolive.order.OrderStatus;
import org.springframework.stereotype.Component;

/**
 * Deterministic, database-grounded fallback answer generator used when no LLM key is configured or on LLM failure.
 */
@Component
public class DeterministicFallbackAnswerGenerator {

    public String generate(SupportOrderContext ctx, DelayReason delayReason, String question) {
        Order order = ctx.order();
        String q = question == null ? "" : question.toLowerCase();

        if (q.contains("who") || q.contains("rider") || q.contains("deliver")) {
            if (ctx.assignment() == null) {
                return "No rider has been assigned to your order yet. Current order status is " + order.getStatus() + ".";
            }
            return "Your order is assigned to rider " + ctx.assignment().getRiderId()
                    + " (current status: " + order.getStatus() + ").";
        }

        if (q.contains("eta") || q.contains("estimated") || q.contains("when") || q.contains("time")) {
            if (order.getStatus() == OrderStatus.DELIVERED) {
                return "Your order has already been delivered.";
            }
            if (order.getStatus() == OrderStatus.CANCELLED) {
                return "Your order has been cancelled.";
            }
            if (ctx.eta() == null || ctx.eta().etaMinutes() == null) {
                return "Estimated delivery time is currently unavailable because live rider location is not yet available. "
                        + "Current status: " + order.getStatus() + ".";
            }
            return "Your estimated delivery time is approximately " + ctx.eta().etaMinutes()
                    + " minutes (" + ctx.eta().distanceKm() + " km away). Current status: " + order.getStatus() + ".";
        }

        if (q.contains("late") || q.contains("delay") || q.contains("why")) {
            return switch (delayReason) {
                case PAYMENT_DELAY -> "Your order is still awaiting payment confirmation (payment status: "
                        + order.getPaymentStatus() + ").";
                case RESTAURANT_PREPARATION_DELAY -> "The restaurant is still preparing your order (status: ACCEPTED).";
                case RIDER_ASSIGNMENT_DELAY -> "Your order is READY and waiting for a rider to accept the delivery.";
                case RIDER_TRAVEL_DELAY -> "Your rider is in transit, and travel is taking longer than usual.";
                case NONE -> "Your order is progressing normally (status: " + order.getStatus() + ").";
                case UNKNOWN -> "Your order status is " + order.getStatus()
                        + ", and there is not enough timing information to determine a specific delay reason.";
            };
        }

        // Default ("Where is my order?" or general status)
        StringBuilder sb = new StringBuilder();
        sb.append("Your order is currently ").append(order.getStatus())
                .append(" (payment status: ").append(order.getPaymentStatus()).append(").");

        if (ctx.assignment() != null) {
            sb.append(" Assigned rider: ").append(ctx.assignment().getRiderId()).append(".");
            if (ctx.riderLocation() != null) {
                sb.append(" Latest coordinates: (")
                        .append(ctx.riderLocation().lat()).append(", ")
                        .append(ctx.riderLocation().lng()).append(").");
            } else {
                sb.append(" Live rider location is currently unavailable.");
            }
        } else {
            sb.append(" No rider is assigned yet.");
        }

        if (ctx.eta() != null && ctx.eta().etaMinutes() != null && order.getStatus() != OrderStatus.DELIVERED) {
            sb.append(" Estimated delivery: ").append(ctx.eta().etaMinutes()).append(" minutes.");
        }
        return sb.toString();
    }
}
