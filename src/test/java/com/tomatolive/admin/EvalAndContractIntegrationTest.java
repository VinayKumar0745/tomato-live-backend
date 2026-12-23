package com.tomatolive.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.dispatch.DispatchStreamWorker;
import com.tomatolive.dispatch.OutboxRelayService;
import com.tomatolive.payment.WebhookSignatureService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.task.scheduling.enabled=false",
        "app.eval.hooks-enabled=true"
})
@AutoConfigureMockMvc
@Testcontainers
class EvalAndContractIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_eval_test")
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

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WebhookSignatureService signatureService;
    @Autowired private OutboxRelayService outboxRelayService;
    @Autowired private DispatchStreamWorker dispatchStreamWorker;
    @Autowired private StringRedisTemplate stringRedisTemplate;

    @BeforeEach
    void flushRedis() {
        stringRedisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    @Test
    void fullEndToEndApiContractAuditUsingGeneratedEvalActors() throws Exception {
        String evalReq = """
                {
                  "riders": 2,
                  "restaurants": 1,
                  "customers": 1,
                  "near": { "lat": 17.3850, "lng": 78.4867 },
                  "rider_capacity": 2
                }
                """;

        // Repeated calls must succeed without email conflicts
        mockMvc.perform(post("/api/eval/actors").contentType(MediaType.APPLICATION_JSON).content(evalReq))
                .andExpect(status().isOk());

        // Clear Redis GEO from the first batch so the 2nd batch's riders are the ones offered in this test
        stringRedisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();

        MvcResult evalRes = mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(evalReq))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riders.length()").value(2))
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants.length()").value(1))
                .andExpect(jsonPath("$.customers.length()").value(1))
                .andReturn();

        JsonNode actors = objectMapper.readTree(evalRes.getResponse().getContentAsString());
        String riderId = actors.get("riders").get(0).get("id").asText();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String restId = actors.get("restaurants").get(0).get("id").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();

        // 1. Rider updates location
        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":17.3851,\"lng\":78.4868}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(true));

        // 2. Customer creates order
        String orderBody = String.format("""
                {
                  "restaurantId": "%s",
                  "items": [{ "itemName": "Dosa", "quantity": 2, "unitPrice": 150.00 }],
                  "deliveryLat": 17.3950,
                  "deliveryLng": 78.4950
                }
                """, restId);
        MvcResult orderRes = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "eval-order-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalAmount").value(300.0))
                .andReturn();
        String orderId = objectMapper.readTree(orderRes.getResponse().getContentAsString()).get("id").asText();

        // 3. Payment webhook
        String webhookBody = String.format(
                "{\"id\":\"evt_eval_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"%s\",\"amount\":300.00}}",
                orderId);
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + signatureService.computeHmacHex(
                Long.toString(ts), webhookBody.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSED"));

        // 4. Restaurant ACCEPTED -> READY
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));

        // 5. Outbox + Redis Streams dispatch -> GET /api/riders/{id}/offers
        outboxRelayService.relayPendingOutbox();
        dispatchStreamWorker.pollAndProcess();

        // Find whichever generated rider received the offer
        String assignedRiderId = null;
        String assignedRiderToken = null;
        String offerId = null;
        for (int i = 0; i < 2; i++) {
            String rId = actors.get("riders").get(i).get("id").asText();
            String rTok = actors.get("riders").get(i).get("token").asText();
            MvcResult offersRes = mockMvc.perform(get("/api/riders/" + rId + "/offers")
                            .header("Authorization", "Bearer " + rTok))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode offers = objectMapper.readTree(offersRes.getResponse().getContentAsString()).get("offers");
            if (!offers.isEmpty()) {
                assignedRiderId = rId;
                assignedRiderToken = rTok;
                offerId = offers.get(0).get("offer_id").asText();
                assertThat(offers.get(0).get("order_id").asText()).isEqualTo(orderId);
                break;
            }
        }
        assertThat(offerId).isNotNull();

        // 6. Accept offer -> PICKED_UP -> Track -> Support -> DELIVERED -> Get Order -> /v3/api-docs
        mockMvc.perform(post("/api/riders/" + assignedRiderId + "/offers/" + offerId + "/accept")
                        .header("Authorization", "Bearer " + assignedRiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(orderId));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + assignedRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PICKED_UP\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + custToken)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted());

        mockMvc.perform(post("/api/support/ask")
                        .header("Authorization", "Bearer " + custToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format("{\"order_id\":\"%s\",\"question\":\"Where is my order?\"}", orderId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_status").value("PICKED_UP"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + assignedRiderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DELIVERED\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + custToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));

        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk());
    }
}
