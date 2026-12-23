package com.tomatolive.dispatch;

import com.tomatolive.auth.JwtService;
import com.tomatolive.common.ApiException;
import com.tomatolive.location.LocationService;
import com.tomatolive.order.DispatchOutbox;
import com.tomatolive.order.DispatchOutboxRepository;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderStatus;
import com.tomatolive.order.PaymentStatus;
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
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

@SpringBootTest(properties = "spring.task.scheduling.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class DispatchConcurrencyIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_test")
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
    @Autowired private UserRepository userRepository;
    @Autowired private RestaurantRepository restaurantRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private OrderRepository orderRepository;
    @Autowired private DispatchOutboxRepository outboxRepository;
    @Autowired private RiderOfferRepository offerRepository;
    @Autowired private RiderAssignmentRepository assignmentRepository;
    @Autowired private LocationService locationService;
    @Autowired private OutboxRelayService outboxRelayService;
    @Autowired private DispatchStreamWorker dispatchStreamWorker;
    @Autowired private DispatchService dispatchService;
    @Autowired private OfferExpirationWorker offerExpirationWorker;
    @Autowired private StringRedisTemplate stringRedisTemplate;
    @Autowired private JwtService jwtService;

    @BeforeEach
    void cleanState() {
        assignmentRepository.deleteAll();
        offerRepository.deleteAll();
        outboxRepository.deleteAll();
        orderRepository.deleteAll();
        riderRepository.deleteAll();
        restaurantRepository.deleteAll();
        userRepository.deleteAll();
        stringRedisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    private Order createReadyOrder(String orderId, String custId, String restId) {
        Order order = new Order(orderId, custId, restId, "idem-" + orderId, "hash-" + orderId,
                new BigDecimal("300.00"), 17.390, 78.490);
        order.setPaymentStatus(PaymentStatus.PAID);
        order.setStatus(OrderStatus.READY);
        return orderRepository.save(order);
    }

    private void seedActorBase() {
        userRepository.save(new User("cust-1", "c1@test.com", "h", Role.CUSTOMER, "Cust 1"));
        userRepository.save(new User("rest-u-1", "ru1@test.com", "h", Role.RESTAURANT, "Rest Owner"));
        restaurantRepository.save(new Restaurant("rest-1", "rest-u-1", "Kitchen", 17.385, 78.4867));
    }

    @Test
    void outboxRelayStreamWorkerSelectsNearestOnlineEligibleRiderAndHandlesDuplicateMessages() throws Exception {
        seedActorBase();
        userRepository.save(new User("ru-1", "r1@test.com", "h", Role.RIDER, "R1"));
        userRepository.save(new User("ru-2", "r2@test.com", "h", Role.RIDER, "R2"));
        userRepository.save(new User("ru-3", "r3@test.com", "h", Role.RIDER, "R3"));

        // r1 is nearest but at full capacity; r2 is next nearest & eligible; r3 is offline
        Rider r1 = new Rider("rider-1", "ru-1", 1);
        r1.setActiveAssignments(1);
        riderRepository.save(r1);
        riderRepository.save(new Rider("rider-2", "ru-2", 2));
        riderRepository.save(new Rider("rider-3", "ru-3", 2));

        locationService.updateLocation("rider-1", 17.3851, 78.4868);
        locationService.updateLocation("rider-2", 17.3880, 78.4890);
        // rider-3 not online in Redis

        Order order = createReadyOrder("ord-1", "cust-1", "rest-1");
        outboxRepository.save(new DispatchOutbox(order.getId(), "ORDER_READY", "{\"orderId\":\"ord-1\"}"));

        int published = outboxRelayService.relayPendingOutbox();
        assertThat(published).isEqualTo(1);
        assertThat(outboxRepository.findByOrderId("ord-1").get(0).getStatus()).isEqualTo("PUBLISHED");

        int processed = dispatchStreamWorker.pollAndProcess();
        assertThat(processed).isEqualTo(1);

        // Duplicate stream message for same order must not create a second offer
        stringRedisTemplate.opsForStream().add(
                StreamRecords.string(Map.of("orderId", "ord-1")).withStreamKey(OutboxRelayService.DISPATCH_STREAM_KEY));
        dispatchStreamWorker.pollAndProcess();

        List<RiderOffer> offers = offerRepository.findAll();
        assertThat(offers).hasSize(1);
        assertThat(offers.get(0).getRiderId()).isEqualTo("rider-2");

        // Verify GET /api/riders/{id}/offers exact JSON format
        String rider2Token = jwtService.generateToken("ru-2", "r2@test.com", Role.RIDER, 60_000);
        mockMvc.perform(get("/api/riders/rider-2/offers")
                        .header("Authorization", "Bearer " + rider2Token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers.length()").value(1))
                .andExpect(jsonPath("$.offers[0].offer_id").value(offers.get(0).getId()))
                .andExpect(jsonPath("$.offers[0].order_id").value("ord-1"));
    }

    @Test
    void expiresOfferRejectsLateAcceptanceAndRetriesNextRider() throws Exception {
        seedActorBase();
        userRepository.save(new User("ru-1", "r1@test.com", "h", Role.RIDER, "R1"));
        userRepository.save(new User("ru-2", "r2@test.com", "h", Role.RIDER, "R2"));
        riderRepository.save(new Rider("rider-1", "ru-1", 2));
        riderRepository.save(new Rider("rider-2", "ru-2", 2));

        locationService.updateLocation("rider-1", 17.3851, 78.4868);
        locationService.updateLocation("rider-2", 17.3890, 78.4900);

        createReadyOrder("ord-exp", "cust-1", "rest-1");
        RiderOffer expiredOffer = offerRepository.save(new RiderOffer(
                "ord-exp", "rider-1", 0.1, Instant.now().minusSeconds(5)));

        // Late acceptance rejected
        String rider1Token = jwtService.generateToken("ru-1", "r1@test.com", Role.RIDER, 60_000);
        mockMvc.perform(post("/api/riders/rider-1/offers/" + expiredOffer.getId() + "/accept")
                        .header("Authorization", "Bearer " + rider1Token))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("OFFER_EXPIRED"));

        // Expiration worker marks EXPIRED and queues retry for rider-2
        int expiredCount = offerExpirationWorker.expirePendingOffers();
        assertThat(expiredCount).isEqualTo(1);
        assertThat(offerRepository.findById(expiredOffer.getId()).orElseThrow().getStatus()).isEqualTo(OfferStatus.EXPIRED);

        outboxRelayService.relayPendingOutbox();
        dispatchStreamWorker.pollAndProcess();

        List<RiderOffer> pendingR2 = offerRepository.findActivePendingByRiderId("rider-2", Instant.now());
        assertThat(pendingR2).hasSize(1);
        assertThat(pendingR2.get(0).getOrderId()).isEqualTo("ord-exp");
    }

    @Test
    void concurrentRiderAcceptanceOnSameOrderAllowsOnlyOneAssignment() throws Exception {
        seedActorBase();
        userRepository.save(new User("ru-1", "r1@test.com", "h", Role.RIDER, "R1"));
        userRepository.save(new User("ru-2", "r2@test.com", "h", Role.RIDER, "R2"));
        riderRepository.save(new Rider("rider-1", "ru-1", 2));
        riderRepository.save(new Rider("rider-2", "ru-2", 2));

        createReadyOrder("ord-race", "cust-1", "rest-1");
        RiderOffer offer1 = offerRepository.save(new RiderOffer("ord-race", "rider-1", 0.2, Instant.now().plusSeconds(30)));
        RiderOffer offer2 = offerRepository.save(new RiderOffer("ord-race", "rider-2", 0.3, Instant.now().plusSeconds(30)));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Callable<Boolean> accept1 = () -> {
            ready.countDown();
            start.await();
            try {
                dispatchService.acceptOffer("rider-1", offer1.getId(), "ru-1");
                return true;
            } catch (ApiException ex) {
                return false;
            }
        };
        Callable<Boolean> accept2 = () -> {
            ready.countDown();
            start.await();
            try {
                dispatchService.acceptOffer("rider-2", offer2.getId(), "ru-2");
                return true;
            } catch (ApiException ex) {
                return false;
            }
        };

        Future<Boolean> f1 = pool.submit(accept1);
        Future<Boolean> f2 = pool.submit(accept2);
        ready.await();
        start.countDown();

        int successes = (f1.get() ? 1 : 0) + (f2.get() ? 1 : 0);
        pool.shutdown();

        assertThat(successes).isEqualTo(1);
        assertThat(assignmentRepository.count()).isEqualTo(1);
    }

    @Test
    void concurrentAcceptancesBySingleRiderNeverExceedMaxCapacity() throws Exception {
        seedActorBase();
        userRepository.save(new User("ru-cap", "rcap@test.com", "h", Role.RIDER, "R Cap"));
        riderRepository.save(new Rider("rider-cap", "ru-cap", 1));

        int orderCount = 5;
        List<RiderOffer> offers = new ArrayList<>();
        for (int i = 0; i < orderCount; i++) {
            String orderId = "ord-cap-" + i;
            createReadyOrder(orderId, "cust-1", "rest-1");
            offers.add(offerRepository.save(new RiderOffer(orderId, "rider-cap", 0.1, Instant.now().plusSeconds(30))));
        }

        ExecutorService pool = Executors.newFixedThreadPool(orderCount);
        CountDownLatch ready = new CountDownLatch(orderCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();

        for (RiderOffer offer : offers) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                try {
                    dispatchService.acceptOffer("rider-cap", offer.getId(), "ru-cap");
                    return true;
                } catch (ApiException ex) {
                    return false;
                }
            }));
        }

        ready.await();
        start.countDown();

        int successes = 0;
        for (Future<Boolean> f : futures) {
            if (f.get()) successes++;
        }
        pool.shutdown();

        Rider updatedRider = riderRepository.findById("rider-cap").orElseThrow();
        assertThat(successes).isEqualTo(1);
        assertThat(updatedRider.getActiveAssignments()).isEqualTo(1);
        assertThat(assignmentRepository.count()).isEqualTo(1);
    }

    @Test
    void recoversUnacknowledgedPendingStreamMessage() throws Exception {
        seedActorBase();
        userRepository.save(new User("ru-rec", "rrec@test.com", "h", Role.RIDER, "R Rec"));
        riderRepository.save(new Rider("rider-rec", "ru-rec", 2));
        locationService.updateLocation("rider-rec", 17.3855, 78.4870);
        createReadyOrder("ord-rec", "cust-1", "rest-1");

        dispatchStreamWorker.ensureConsumerGroup();
        stringRedisTemplate.opsForStream().add(
                StreamRecords.string(Map.of("orderId", "ord-rec")).withStreamKey(OutboxRelayService.DISPATCH_STREAM_KEY));

        // Simulate a crashed consumer reading without XACK
        stringRedisTemplate.opsForStream().read(
                org.springframework.data.redis.connection.stream.Consumer.from(
                        OutboxRelayService.DISPATCH_CONSUMER_GROUP, "crashed-worker"),
                org.springframework.data.redis.connection.stream.StreamReadOptions.empty().count(1),
                org.springframework.data.redis.connection.stream.StreamOffset.create(
                        OutboxRelayService.DISPATCH_STREAM_KEY,
                        org.springframework.data.redis.connection.stream.ReadOffset.lastConsumed())
        );

        Thread.sleep(150);
        int recovered = dispatchStreamWorker.recoverPendingMessages(Duration.ofMillis(50));
        assertThat(recovered).isEqualTo(1);

        Optional<RiderOffer> offer = offerRepository.findAll().stream().findFirst();
        assertThat(offer).isPresent();
        assertThat(offer.get().getOrderId()).isEqualTo("ord-rec");
        assertThat(offer.get().getRiderId()).isEqualTo("rider-rec");
    }
}
