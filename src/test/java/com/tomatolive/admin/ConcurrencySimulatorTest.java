package com.tomatolive.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.payment.WebhookSignatureService;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Repeatable HTTP-level concurrency & load simulator:
 * 200 orders, 100 moving riders (5s GPS pings), 10 restaurants, 50 customers.
 * Verifies all PostgreSQL concurrency invariants after completion.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.eval.hooks-enabled=true",
                "app.dispatch.offer-ttl-seconds=6"
        }
)
@Testcontainers
class ConcurrencySimulatorTest {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencySimulatorTest.class);

    private static final int NUM_ORDERS = 200;
    private static final int NUM_RIDERS = 100;
    private static final int NUM_RESTAURANTS = 10;
    private static final int NUM_CUSTOMERS = 50;
    private static final int RIDER_CAPACITY = 2;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_sim")
            .withUsername("tomato")
            .withPassword("tomato");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WebhookSignatureService signatureService;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void runs200OrdersAnd100MovingRidersAndVerifiesAllPostgresInvariants() throws Exception {
        // 1. Seed actors via POST /api/eval/actors
        String evalBody = String.format("""
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "near": { "lat": 17.3850, "lng": 78.4867 },
                  "rider_capacity": %d
                }
                """, NUM_RIDERS, NUM_RESTAURANTS, NUM_CUSTOMERS, RIDER_CAPACITY);
        ResponseEntity<String> evalRes = postJson("/api/eval/actors", null, null, evalBody);
        assertThat(evalRes.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode actors = objectMapper.readTree(evalRes.getBody());

        List<JsonNode> riders = toList(actors.get("riders"));
        List<JsonNode> restaurants = toList(actors.get("restaurants"));
        List<JsonNode> customers = toList(actors.get("customers"));

        AtomicInteger failedRequests = new AtomicInteger();
        AtomicLong totalLatencyMs = new AtomicLong();
        AtomicLong maxLatencyMs = new AtomicLong();
        AtomicLong requestCount = new AtomicLong();

        // 2. Start 100 moving riders sending location pings every 5 seconds
        ScheduledExecutorService locationScheduler = Executors.newScheduledThreadPool(8);
        locationScheduler.scheduleAtFixedRate(() -> {
            for (JsonNode r : riders) {
                double lat = 17.3850 + ThreadLocalRandom.current().nextDouble(-0.008, 0.008);
                double lng = 78.4867 + ThreadLocalRandom.current().nextDouble(-0.008, 0.008);
                try {
                    postJson("/api/riders/" + r.get("id").asText() + "/location",
                            r.get("token").asText(), null,
                            String.format("{\"lat\":%f,\"lng\":%f}", lat, lng));
                } catch (Exception ignored) {
                }
            }
        }, 0, 5, TimeUnit.SECONDS);

        // 3. Concurrently create 200 orders, pay via webhook (+ duplicate retries), and mark READY
        ExecutorService orderPool = Executors.newFixedThreadPool(20);
        CountDownLatch orderLatch = new CountDownLatch(NUM_ORDERS);
        Map<String, String> orderToRestToken = new ConcurrentHashMap<>();

        for (int i = 0; i < NUM_ORDERS; i++) {
            final int idx = i;
            orderPool.submit(() -> {
                try {
                    JsonNode cust = customers.get(idx % customers.size());
                    JsonNode rest = restaurants.get(idx % restaurants.size());
                    String custToken = cust.get("token").asText();
                    String restId = rest.get("id").asText();
                    String restToken = rest.get("token").asText();

                    String orderBody = String.format("""
                            {
                              "restaurantId": "%s",
                              "items": [{ "itemName": "Meal", "quantity": 1, "unitPrice": 250.00 }],
                              "deliveryLat": 17.3920,
                              "deliveryLng": 78.4920
                            }
                            """, restId);

                    long t0 = System.currentTimeMillis();
                    ResponseEntity<String> ordRes = postJson("/api/orders", custToken, "sim-idem-" + idx, orderBody);
                    recordLatency(System.currentTimeMillis() - t0, totalLatencyMs, maxLatencyMs, requestCount);
                    if (!ordRes.getStatusCode().is2xxSuccessful()) {
                        failedRequests.incrementAndGet();
                        return;
                    }
                    String orderId = objectMapper.readTree(ordRes.getBody()).get("id").asText();
                    orderToRestToken.put(orderId, restToken);

                    // Payment webhook (+ 20% duplicate retry)
                    String payBody = String.format(
                            "{\"id\":\"evt_sim_%d\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"%s\",\"amount\":250.00}}",
                            idx, orderId);
                    long ts = Instant.now().getEpochSecond();
                    String sig = "t=" + ts + ",v1=" + signatureService.computeHmacHex(
                            Long.toString(ts), payBody.getBytes(StandardCharsets.UTF_8));
                    ResponseEntity<String> payRes = postWebhook(payBody, sig);
                    if (!payRes.getStatusCode().is2xxSuccessful()) {
                        failedRequests.incrementAndGet();
                        return;
                    }
                    if (idx % 5 == 0) {
                        postWebhook(payBody, sig);
                    }

                    // Restaurant ACCEPTED -> READY
                    ResponseEntity<String> accRes = postJson("/api/orders/" + orderId + "/status", restToken, null, "{\"status\":\"ACCEPTED\"}");
                    ResponseEntity<String> rdyRes = postJson("/api/orders/" + orderId + "/status", restToken, null, "{\"status\":\"READY\"}");
                    if (!accRes.getStatusCode().is2xxSuccessful() || !rdyRes.getStatusCode().is2xxSuccessful()) {
                        failedRequests.incrementAndGet();
                    }
                } catch (Exception ex) {
                    failedRequests.incrementAndGet();
                } finally {
                    orderLatch.countDown();
                }
            });
        }
        orderLatch.await(120, TimeUnit.SECONDS);
        orderPool.shutdown();

        // 4. Rider offer polling, randomized acceptance/skip, and PICKED_UP -> DELIVERED
        ExecutorService riderPool = Executors.newFixedThreadPool(16);
        long deadline = System.currentTimeMillis() + 35_000;
        Map<String, String> deliveredOrders = new ConcurrentHashMap<>();

        while (System.currentTimeMillis() < deadline && deliveredOrders.size() < NUM_ORDERS) {
            List<Future<?>> round = new ArrayList<>();
            for (JsonNode r : riders) {
                round.add(riderPool.submit(() -> {
                    String riderId = r.get("id").asText();
                    String riderToken = r.get("token").asText();
                    try {
                        ResponseEntity<String> offersRes = getWithToken("/api/riders/" + riderId + "/offers", riderToken);
                        if (!offersRes.getStatusCode().is2xxSuccessful() || offersRes.getBody() == null) {
                            return;
                        }
                        JsonNode offers = objectMapper.readTree(offersRes.getBody()).get("offers");
                        for (JsonNode o : offers) {
                            // 85% accept, 15% ignore to exercise expiration + reassignment
                            if (ThreadLocalRandom.current().nextInt(100) < 15) {
                                continue;
                            }
                            String offerId = o.get("offer_id").asText();
                            String orderId = o.get("order_id").asText();
                            ResponseEntity<String> accRes = postJson(
                                    "/api/riders/" + riderId + "/offers/" + offerId + "/accept",
                                    riderToken, null, "{}");
                            if (accRes.getStatusCode().is2xxSuccessful()) {
                                postJson("/api/orders/" + orderId + "/status", riderToken, null, "{\"status\":\"PICKED_UP\"}");
                                ResponseEntity<String> delRes = postJson(
                                        "/api/orders/" + orderId + "/status", riderToken, null, "{\"status\":\"DELIVERED\"}");
                                if (delRes.getStatusCode().is2xxSuccessful()) {
                                    deliveredOrders.put(orderId, riderId);
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }));
            }
            for (Future<?> f : round) {
                f.get();
            }
            Thread.sleep(600);
        }

        riderPool.shutdown();
        locationScheduler.shutdownNow();

        // 5. Verify PostgreSQL invariants directly
        Integer doubleAssignments = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT order_id FROM rider_assignments GROUP BY order_id HAVING COUNT(*) > 1) t",
                Integer.class);
        Integer capacityViolations = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM riders WHERE active_assignments > max_capacity OR active_assignments < 0",
                Integer.class);
        Integer acceptedExpiredOffers = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_offers o JOIN rider_assignments a ON o.order_id = a.order_id AND o.rider_id = a.rider_id " +
                        "WHERE o.status = 'EXPIRED'",
                Integer.class);
        Integer deliveredWithActiveAssign = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders o JOIN rider_assignments a ON o.id = a.order_id " +
                        "WHERE o.status = 'DELIVERED' AND a.status = 'ASSIGNED'",
                Integer.class);
        Integer duplicateIdempotency = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT customer_id, idempotency_key FROM orders GROUP BY customer_id, idempotency_key HAVING COUNT(*) > 1) t",
                Integer.class);
        Integer duplicateWebhooks = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT event_id FROM payment_webhook_events GROUP BY event_id HAVING COUNT(*) > 1) t",
                Integer.class);

        Integer ordersCreated = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Integer.class);
        Integer ordersAssigned = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rider_assignments", Integer.class);
        Integer ordersDelivered = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders WHERE status = 'DELIVERED'", Integer.class);
        Integer offersCreated = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rider_offers", Integer.class);
        Integer offersAccepted = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rider_offers WHERE status = 'ACCEPTED'", Integer.class);
        Integer offersExpired = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM rider_offers WHERE status = 'EXPIRED'", Integer.class);

        double avgLatencyMs = requestCount.get() == 0 ? 0 : (double) totalLatencyMs.get() / requestCount.get();

        log.info("=== SIMULATION SUMMARY ===");
        log.info("Orders Created={}, Assigned={}, Delivered={}", ordersCreated, ordersAssigned, ordersDelivered);
        log.info("Offers Created={}, Accepted={}, Expired={}", offersCreated, offersAccepted, offersExpired);
        log.info("Failed Requests={}, AvgOrderLatencyMs={}, MaxOrderLatencyMs={}",
                failedRequests.get(), String.format("%.2f", avgLatencyMs), maxLatencyMs.get());
        log.info("Invariants -> DoubleAssignments={}, CapacityViolations={}, AcceptedExpired={}, DeliveredActive={}, DupIdem={}, DupWebhooks={}",
                doubleAssignments, capacityViolations, acceptedExpiredOffers, deliveredWithActiveAssign, duplicateIdempotency, duplicateWebhooks);

        assertThat(ordersCreated).isEqualTo(NUM_ORDERS);
        assertThat(ordersAssigned).isGreaterThan(0);
        assertThat(ordersDelivered).isGreaterThan(0);
        assertThat(doubleAssignments).isZero();
        assertThat(capacityViolations).isZero();
        assertThat(acceptedExpiredOffers).isZero();
        assertThat(deliveredWithActiveAssign).isZero();
        assertThat(duplicateIdempotency).isZero();
        assertThat(duplicateWebhooks).isZero();
    }

    private ResponseEntity<String> postJson(String path, String bearerToken, String idempotencyKey, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) headers.setBearerAuth(bearerToken);
        if (idempotencyKey != null) headers.set("Idempotency-Key", idempotencyKey);
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(jsonBody, headers), String.class);
    }

    private ResponseEntity<String> postWebhook(String body, String signature) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Signature", signature);
        return restTemplate.exchange("/api/payments/webhook", HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> getWithToken(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearerToken);
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private List<JsonNode> toList(JsonNode array) {
        List<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return Collections.unmodifiableList(list);
    }

    private void recordLatency(long ms, AtomicLong total, AtomicLong max, AtomicLong count) {
        total.addAndGet(ms);
        count.incrementAndGet();
        max.accumulateAndGet(ms, Math::max);
    }
}
