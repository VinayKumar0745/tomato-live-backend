package com.tomatolive.payment;

import com.tomatolive.common.ApiException;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.PaymentStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Processes verified payment webhooks idempotently inside PostgreSQL transactions.
 * Updates payment status to PAID without automatically accepting the order.
 */
@Service
public class PaymentWebhookService {

    private static final String EVENT_PAYMENT_SUCCEEDED = "payment.succeeded";

    private final PaymentWebhookEventRepository webhookEventRepository;
    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final TransactionTemplate transactionTemplate;

    public PaymentWebhookService(
            PaymentWebhookEventRepository webhookEventRepository,
            PaymentRepository paymentRepository,
            OrderRepository orderRepository,
            TransactionTemplate transactionTemplate
    ) {
        this.webhookEventRepository = webhookEventRepository;
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.transactionTemplate = transactionTemplate;
    }

    public WebhookAckResponse processWebhook(PaymentWebhookPayload payload) {
        if (!EVENT_PAYMENT_SUCCEEDED.equals(payload.type())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_EVENT_TYPE",
                    "Unsupported webhook event type: " + payload.type());
        }

        if (webhookEventRepository.existsByEventId(payload.id())) {
            return new WebhookAckResponse(true, payload.id(), "ALREADY_PROCESSED");
        }

        try {
            return transactionTemplate.execute(status -> processInTransaction(payload));
        } catch (DataIntegrityViolationException ex) {
            // Concurrent duplicate delivery of the same event_id
            return new WebhookAckResponse(true, payload.id(), "ALREADY_PROCESSED");
        }
    }

    private WebhookAckResponse processInTransaction(PaymentWebhookPayload payload) {
        String orderId = payload.data().orderId();

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                        "Order not found: " + orderId));

        if (order.getTotalAmount().compareTo(payload.data().amount()) != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "AMOUNT_MISMATCH",
                    "Payment amount does not match order total");
        }

        webhookEventRepository.saveAndFlush(new PaymentWebhookEvent(payload.id(), payload.type(), orderId));

        order.setPaymentStatus(PaymentStatus.PAID);
        orderRepository.save(order);

        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseGet(() -> new Payment(orderId, order.getTotalAmount(), "SUCCEEDED"));
        payment.setStatus("SUCCEEDED");
        paymentRepository.save(payment);

        return new WebhookAckResponse(true, payload.id(), "PROCESSED");
    }
}
