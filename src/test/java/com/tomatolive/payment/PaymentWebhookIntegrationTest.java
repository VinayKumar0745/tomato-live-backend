package com.tomatolive.payment;

import com.tomatolive.order.Order;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.order.PaymentStatus;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.restaurant.RestaurantRepository;
import com.tomatolive.user.Role;
import com.tomatolive.user.User;
import com.tomatolive.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.task.scheduling.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class PaymentWebhookIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_pay_test")
            .withUsername("tomato")
            .withPassword("tomato");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private WebhookSignatureService signatureService;
    @Autowired private PaymentWebhookEventRepository webhookEventRepository;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private UserRepository userRepository;

    private String orderId;

    @BeforeEach
    void setUp() {
        paymentRepository.deleteAll();
        webhookEventRepository.deleteAll();
        orderRepository.deleteAll();
        restaurantRepository.deleteAll();
        userRepository.deleteAll();

        userRepository.save(new User("cust-p1", "cp1@test.com", "h", Role.CUSTOMER, "Cust"));
        userRepository.save(new User("rest-p1", "rp1@test.com", "h", Role.RESTAURANT, "Rest"));
        restaurantRepository.save(new Restaurant("rest-1", "rest-p1", "Kitchen", 17.385, 78.4867));

        Order order = orderRepository.save(new Order(
                "ord-pay-1", "cust-p1", "rest-1", "idem-pay-1", "hash-pay-1",
                new BigDecimal("499.00"), 17.39, 78.49));
        orderId = order.getId();
    }

    private String sign(long timestamp, String rawBody) {
        String hex = signatureService.computeHmacHex(Long.toString(timestamp), rawBody.getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + hex;
    }

    private String validPayload(String eventId, String type, String targetOrderId, String amount) {
        return String.format(
                "{\"id\":\"%s\",\"type\":\"%s\",\"data\":{\"order_id\":\"%s\",\"amount\":%s}}",
                eventId, type, targetOrderId, amount);
    }

    @Test
    void processesValidWebhookUpdatesPaymentStatusWithoutAutoAcceptingOrder() throws Exception {
        String body = validPayload("evt_1", "payment.succeeded", orderId, "499.00");
        long ts = Instant.now().getEpochSecond();

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(ts, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.received").value(true))
                .andExpect(jsonPath("$.eventId").value("evt_1"))
                .andExpect(jsonPath("$.status").value("PROCESSED"));

        Order updated = orderRepository.findById(orderId).orElseThrow();
        assertThat(updated.getPaymentStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(updated.getStatus()).isEqualTo(OrderStatus.PLACED);
        assertThat(paymentRepository.findByOrderId(orderId)).isPresent();
        assertThat(webhookEventRepository.existsByEventId("evt_1")).isTrue();
    }

    @Test
    void rejectsMissingInvalidMalformedAndOutOfWindowSignaturesWithoutModifyingState() throws Exception {
        String body = validPayload("evt_bad_sig", "payment.succeeded", orderId, "499.00");
        long now = Instant.now().getEpochSecond();

        // Missing signature
        mockMvc.perform(post("/api/payments/webhook").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

        // Invalid signature
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "t=" + now + ",v1=0000deadbeef")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

        // Malformed signature
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", "malformed-header")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

        // Expired timestamp (> 5 mins ago)
        long expiredTs = now - 360;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(expiredTs, body))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("SIGNATURE_EXPIRED"));

        // Future timestamp (> 5 mins ahead)
        long futureTs = now + 360;
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(futureTs, body))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("SIGNATURE_EXPIRED"));

        Order unchanged = orderRepository.findById(orderId).orElseThrow();
        assertThat(unchanged.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(paymentRepository.count()).isZero();
        assertThat(webhookEventRepository.count()).isZero();
    }

    @Test
    void rejectsInvalidJsonUnsupportedEventMissingOrderAndAmountMismatch() throws Exception {
        long ts = Instant.now().getEpochSecond();

        // Invalid JSON
        String badJson = "{not-valid-json";
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(ts, badJson))
                        .contentType(MediaType.APPLICATION_JSON).content(badJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_PAYLOAD"));

        // Unsupported event type
        String unsupported = validPayload("evt_unsup", "payment.refunded", orderId, "499.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(ts, unsupported))
                        .contentType(MediaType.APPLICATION_JSON).content(unsupported))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_EVENT_TYPE"));

        // Non-existent order
        String missingOrder = validPayload("evt_no_ord", "payment.succeeded", "missing-order", "499.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(ts, missingOrder))
                        .contentType(MediaType.APPLICATION_JSON).content(missingOrder))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ORDER_NOT_FOUND"));

        // Amount mismatch
        String mismatch = validPayload("evt_mismatch", "payment.succeeded", orderId, "100.00");
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sign(ts, mismatch))
                        .contentType(MediaType.APPLICATION_JSON).content(mismatch))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("AMOUNT_MISMATCH"));

        assertThat(orderRepository.findById(orderId).orElseThrow().getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(webhookEventRepository.count()).isZero();
    }

    @Test
    void handlesDuplicateAndConcurrentDuplicateWebhooksIdempotently() throws Exception {
        String body = validPayload("evt_dup_1", "payment.succeeded", orderId, "499.00");
        long ts = Instant.now().getEpochSecond();
        String sig = sign(ts, body);

        // First call
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSED"));

        // Replay call
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ALREADY_PROCESSED"));

        // Concurrent duplicate burst on a fresh order
        Order ord2 = orderRepository.save(new Order(
                "ord-pay-2", "cust-p1", "rest-1", "idem-pay-2", "hash-pay-2",
                new BigDecimal("499.00"), 17.39, 78.49));
        String body2 = validPayload("evt_conc_1", "payment.succeeded", ord2.getId(), "499.00");
        String sig2 = sign(ts, body2);

        int threads = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            Callable<Integer> task = () -> {
                ready.countDown();
                start.await();
                MvcResult res = mockMvc.perform(post("/api/payments/webhook")
                                .header("X-Signature", sig2)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body2))
                        .andReturn();
                return res.getResponse().getStatus();
            };
            futures.add(pool.submit(task));
        }
        ready.await();
        start.countDown();
        for (Future<Integer> f : futures) {
            assertThat(f.get()).isEqualTo(200);
        }
        pool.shutdown();

        assertThat(paymentRepository.count()).isEqualTo(2);
        assertThat(webhookEventRepository.count()).isEqualTo(2);
    }
}
