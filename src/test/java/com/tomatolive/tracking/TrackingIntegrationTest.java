package com.tomatolive.tracking;

import com.tomatolive.auth.AuthUserPrincipal;
import com.tomatolive.auth.JwtService;
import com.tomatolive.dispatch.RiderAssignment;
import com.tomatolive.dispatch.RiderAssignmentRepository;
import com.tomatolive.location.LocationService;
import com.tomatolive.order.Order;
import com.tomatolive.order.OrderRepository;
import com.tomatolive.order.OrderService;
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

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.task.scheduling.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
class TrackingIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("tomato_track_test")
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
    @Autowired private RiderAssignmentRepository assignmentRepository;
    @Autowired private LocationService locationService;
    @Autowired private OrderService orderService;
    @Autowired private TrackingService trackingService;
    @Autowired private StringRedisTemplate stringRedisTemplate;
    @Autowired private JwtService jwtService;

    private String cust1Token;
    private String cust2Token;
    private AuthUserPrincipal riderPrincipal;

    @BeforeEach
    void setUp() {
        assignmentRepository.deleteAll();
        orderRepository.deleteAll();
        riderRepository.deleteAll();
        restaurantRepository.deleteAll();
        userRepository.deleteAll();
        stringRedisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();

        userRepository.save(new User("cust-1", "c1@track.com", "h", Role.CUSTOMER, "Cust 1"));
        userRepository.save(new User("cust-2", "c2@track.com", "h", Role.CUSTOMER, "Cust 2"));
        userRepository.save(new User("rest-u1", "r1@track.com", "h", Role.RESTAURANT, "Rest 1"));
        userRepository.save(new User("rider-u1", "ru1@track.com", "h", Role.RIDER, "Rider 1"));

        restaurantRepository.save(new Restaurant("rest-1", "rest-u1", "Kitchen", 17.3850, 78.4867));
        riderRepository.save(new Rider("rider-1", "rider-u1", 2));

        cust1Token = jwtService.generateToken("cust-1", "c1@track.com", Role.CUSTOMER, 60_000);
        cust2Token = jwtService.generateToken("cust-2", "c2@track.com", Role.CUSTOMER, 60_000);
        riderPrincipal = new AuthUserPrincipal("rider-u1", "ru1@track.com", Role.RIDER);
    }

    @Test
    void enforcesAuthOwnershipAndNotFoundOnTrackEndpoint() throws Exception {
        orderRepository.save(new Order("ord-t1", "cust-1", "rest-1", "k1", "h1",
                new BigDecimal("250.00"), 17.4000, 78.5000));

        mockMvc.perform(get("/api/orders/ord-t1/track"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/orders/ord-t1/track")
                        .header("Authorization", "Bearer " + cust2Token))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/orders/nonexistent/track")
                        .header("Authorization", "Bearer " + cust1Token))
                .andExpect(status().isNotFound());
    }

    @Test
    void streamsSnapshotPubSubLocationUpdatesStatusChangesHeartbeatsAndCleansUpOnTerminal() throws Exception {
        Order ord1 = new Order("ord-live-1", "cust-1", "rest-1", "kl1", "hl1",
                new BigDecimal("350.00"), 17.4100, 78.5100);
        ord1.setPaymentStatus(PaymentStatus.PAID);
        ord1.setStatus(OrderStatus.READY);
        orderRepository.save(ord1);

        Order ord2 = new Order("ord-live-2", "cust-2", "rest-1", "kl2", "hl2",
                new BigDecimal("200.00"), 17.4200, 78.5200);
        orderRepository.save(ord2);

        // Subscribe customer 1 (unassigned order -> valid snapshot with null rider/ETA) and customer 2
        MvcResult res1 = mockMvc.perform(get("/api/orders/ord-live-1/track")
                        .header("Authorization", "Bearer " + cust1Token)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult res2 = mockMvc.perform(get("/api/orders/ord-live-2/track")
                        .header("Authorization", "Bearer " + cust2Token)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();

        assertThat(trackingService.getActiveConnectionCount("ord-live-1")).isEqualTo(1);
        assertThat(trackingService.getActiveConnectionCount("ord-live-2")).isEqualTo(1);

        // Assign rider-1 to ord-live-1 and send Redis GEO location update (triggers Redis Pub/Sub)
        assignmentRepository.save(new RiderAssignment("ord-live-1", "rider-1"));
        locationService.updateLocation("rider-1", 17.3900, 78.4900);

        // Wait briefly for Redis Pub/Sub listener delivery
        Thread.sleep(400);

        // Heartbeat
        trackingService.sendHeartbeats();

        // Transition ord-live-1 to PICKED_UP -> DELIVERED (sends FINAL_UPDATE and closes emitter)
        orderService.updateStatus("ord-live-1", riderPrincipal, OrderStatus.PICKED_UP);
        Thread.sleep(300);
        orderService.updateStatus("ord-live-1", riderPrincipal, OrderStatus.DELIVERED);
        Thread.sleep(400);

        String stream1 = res1.getResponse().getContentAsString();
        String stream2 = res2.getResponse().getContentAsString();

        assertThat(stream1).contains("event:SNAPSHOT");
        assertThat(stream1).contains("event:TRACKING_UPDATE");
        assertThat(stream1).contains("event:HEARTBEAT");
        assertThat(stream1).contains("event:FINAL_UPDATE");
        assertThat(stream1).contains("\"order_id\":\"ord-live-1\"");
        assertThat(stream1).contains("\"order_status\":\"DELIVERED\"");
        assertThat(stream1).contains("\"id\":\"rider-1\"");

        // Customer 2 must never receive Customer 1's order updates
        assertThat(stream2).contains("\"order_id\":\"ord-live-2\"");
        assertThat(stream2).doesNotContain("ord-live-1");

        // Terminal state cleans up ord-live-1 emitter
        assertThat(trackingService.getActiveConnectionCount("ord-live-1")).isZero();
    }
}
