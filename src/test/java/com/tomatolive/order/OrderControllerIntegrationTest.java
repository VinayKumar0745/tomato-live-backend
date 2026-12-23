package com.tomatolive.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.JwtService;
import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.dispatch.RiderAssignmentRepository;
import com.tomatolive.restaurant.Restaurant;
import com.tomatolive.restaurant.RestaurantRepository;
import com.tomatolive.rider.Rider;
import com.tomatolive.rider.RiderRepository;
import com.tomatolive.user.Role;
import com.tomatolive.user.User;
import com.tomatolive.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrderControllerIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository userRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private OrderItemRepository orderItemRepository;
    @Autowired private OrderStatusHistoryRepository historyRepository;
    @Autowired private DispatchOutboxRepository outboxRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private RiderAssignmentRepository assignmentRepository;
    @Autowired private JwtService jwtService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private String customerToken;
    private String otherCustomerToken;
    private String restaurantToken;
    private String otherRestaurantToken;
    private String riderToken;
    private String otherRiderToken;
    private String restaurantId;

    @BeforeEach
    void setUp() {
        assignmentRepository.deleteAll();
        outboxRepository.deleteAll();
        historyRepository.deleteAll();
        orderItemRepository.deleteAll();
        orderRepository.deleteAll();
        riderRepository.deleteAll();
        restaurantRepository.deleteAll();
        userRepository.deleteAll();

        userRepository.save(new User("cust-1", "cust1@example.com", "hash", Role.CUSTOMER, "Customer One"));
        userRepository.save(new User("cust-2", "cust2@example.com", "hash", Role.CUSTOMER, "Customer Two"));
        userRepository.save(new User("rest-owner-1", "rest1@example.com", "hash", Role.RESTAURANT, "Rest Owner 1"));
        userRepository.save(new User("rest-owner-2", "rest2@example.com", "hash", Role.RESTAURANT, "Rest Owner 2"));
        userRepository.save(new User("rider-user-1", "rider1@example.com", "hash", Role.RIDER, "Rider 1"));
        userRepository.save(new User("rider-user-2", "rider2@example.com", "hash", Role.RIDER, "Rider 2"));

        riderRepository.save(new Rider("rider-1", "rider-user-1", 2));
        riderRepository.save(new Rider("rider-2", "rider-user-2", 2));

        Restaurant rest = restaurantRepository.save(new Restaurant("rest-1", "rest-owner-1", "Tomato Kitchen", 17.385, 78.4867));
        restaurantId = rest.getId();

        customerToken = jwtService.generateToken("cust-1", "cust1@example.com", Role.CUSTOMER, 60_000);
        otherCustomerToken = jwtService.generateToken("cust-2", "cust2@example.com", Role.CUSTOMER, 60_000);
        restaurantToken = jwtService.generateToken("rest-owner-1", "rest1@example.com", Role.RESTAURANT, 60_000);
        otherRestaurantToken = jwtService.generateToken("rest-owner-2", "rest2@example.com", Role.RESTAURANT, 60_000);
        riderToken = jwtService.generateToken("rider-user-1", "rider1@example.com", Role.RIDER, 60_000);
        otherRiderToken = jwtService.generateToken("rider-user-2", "rider2@example.com", Role.RIDER, 60_000);
    }

    private CreateOrderRequest sampleRequest() {
        return new CreateOrderRequest(
                restaurantId,
                List.of(
                        new CreateOrderRequest.OrderItemRequest("Biryani", 2, new BigDecimal("220.00")),
                        new CreateOrderRequest.OrderItemRequest("Lassi", 1, new BigDecimal("60.00"))
                ),
                17.390,
                78.490
        );
    }

    @Test
    void createsOrderAndCalculatesServerSideTotal() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-create-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleRequest())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.customerId").value("cust-1"))
                .andExpect(jsonPath("$.restaurantId").value(restaurantId))
                .andExpect(jsonPath("$.totalAmount").value(500.0))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.paymentStatus").value("PENDING"))
                .andExpect(jsonPath("$.statusHistory.length()").value(1))
                .andExpect(jsonPath("$.statusHistory[0].toStatus").value("PLACED"));
    }

    @Test
    void rejectsMissingIdempotencyKey() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleRequest())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("MISSING_HEADER"));
    }

    @Test
    void returnsOriginalOrderOnSameKeyAndSamePayload() throws Exception {
        String body = objectMapper.writeValueAsString(sampleRequest());

        MvcResult first = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-replay-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();

        MvcResult second = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-replay-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        String firstId = objectMapper.readTree(first.getResponse().getContentAsString()).get("id").asText();
        String secondId = objectMapper.readTree(second.getResponse().getContentAsString()).get("id").asText();
        assertThat(secondId).isEqualTo(firstId);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    void returnsConflictOnSameKeyWithDifferentPayload() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-conflict-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleRequest())))
                .andExpect(status().isCreated());

        CreateOrderRequest modified = new CreateOrderRequest(
                restaurantId,
                List.of(new CreateOrderRequest.OrderItemRequest("Dosa", 1, new BigDecimal("100.00"))),
                17.390,
                78.490
        );

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-conflict-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(modified)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void preventsDuplicateOrdersUnderConcurrentRequests() throws Exception {
        int threads = 5;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        String body = objectMapper.writeValueAsString(sampleRequest());

        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Callable<String> task = () -> {
                ready.countDown();
                start.await();
                MvcResult res = mockMvc.perform(post("/api/orders")
                                .header("Authorization", "Bearer " + customerToken)
                                .header("Idempotency-Key", "key-concurrent-1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andReturn();
                assertThat(res.getResponse().getStatus()).isIn(200, 201);
                JsonNode node = objectMapper.readTree(res.getResponse().getContentAsString());
                return node.get("id").asText();
            };
            futures.add(pool.submit(task));
        }

        ready.await();
        start.countDown();

        Set<String> ids = new HashSet<>();
        for (Future<String> f : futures) {
            ids.add(f.get());
        }
        pool.shutdown();

        assertThat(ids).hasSize(1);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    void rejectsInvalidRestaurantAndInvalidItems() throws Exception {
        CreateOrderRequest unknownRest = new CreateOrderRequest(
                "missing-rest",
                List.of(new CreateOrderRequest.OrderItemRequest("Pizza", 1, new BigDecimal("200.00"))),
                17.39, 78.49
        );
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-bad-rest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(unknownRest)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("RESTAURANT_NOT_FOUND"));

        CreateOrderRequest emptyItems = new CreateOrderRequest(restaurantId, List.of(), 17.39, 78.49);
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-bad-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(emptyItems)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
    }

    @Test
    void rejectsAcceptanceBeforePaymentAndExecutesFullLifecycleAfterPayment() throws Exception {
        MvcResult created = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-lifecycle-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleRequest())))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asText();

        // Cannot accept before payment succeeds
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_REQUIRED"));

        // Simulate payment succeeded
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.setPaymentStatus(PaymentStatus.PAID);
        orderRepository.save(order);

        // Skipping state PLACED -> READY is rejected
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVALID_STATUS_TRANSITION"));

        // PLACED -> ACCEPTED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        // ACCEPTED -> READY (also writes dispatch_outbox)
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));
        assertThat(outboxRepository.findByOrderId(orderId)).hasSize(1);

        // Assign rider-1
        assignmentRepository.save(new RiderAssignment(orderId, "rider-1"));

        // Unassigned rider rejected
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + otherRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isForbidden());

        // Assigned rider: READY -> PICKED_UP -> DELIVERED
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PICKED_UP"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"))
                .andExpect(jsonPath("$.statusHistory.length()").value(5));
    }

    @Test
    void enforcesOwnershipOnStatusAndRetrieval() throws Exception {
        MvcResult created = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "key-authz-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(sampleRequest())))
                .andExpect(status().isCreated())
                .andReturn();
        String orderId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asText();

        // Owner customer and owner restaurant can read
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + restaurantToken))
                .andExpect(status().isOk());

        // Other customer, other restaurant, and unassigned rider cannot read
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + otherCustomerToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + otherRestaurantToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + otherRiderToken))
                .andExpect(status().isForbidden());

        // Customer or other restaurant cannot accept order
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.setPaymentStatus(PaymentStatus.PAID);
        orderRepository.save(order);

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + otherRestaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isForbidden());
    }
}
