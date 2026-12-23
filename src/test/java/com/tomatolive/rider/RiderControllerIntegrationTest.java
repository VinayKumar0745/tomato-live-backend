package com.tomatolive.rider;

import com.tomatolive.auth.JwtService;
import com.tomatolive.location.LocationService;
import com.tomatolive.user.Role;
import com.tomatolive.user.User;
import com.tomatolive.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RiderControllerIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private RiderRepository riderRepository;
    @Autowired private JwtService jwtService;

    @MockitoBean
    private LocationService locationService;

    private String rider1Token;
    private String rider2Token;
    private String customerToken;

    @BeforeEach
    void setUp() {
        riderRepository.deleteAll();
        userRepository.deleteAll();

        userRepository.save(new User("u-rider-1", "r1@example.com", "hash", Role.RIDER, "Rider One"));
        userRepository.save(new User("u-rider-2", "r2@example.com", "hash", Role.RIDER, "Rider Two"));
        userRepository.save(new User("u-cust-1", "c1@example.com", "hash", Role.CUSTOMER, "Customer One"));

        riderRepository.save(new Rider("rider-1", "u-rider-1", 2));
        riderRepository.save(new Rider("rider-2", "u-rider-2", 2));

        rider1Token = jwtService.generateToken("u-rider-1", "r1@example.com", Role.RIDER, 60_000);
        rider2Token = jwtService.generateToken("u-rider-2", "r2@example.com", Role.RIDER, 60_000);
        customerToken = jwtService.generateToken("u-cust-1", "c1@example.com", Role.CUSTOMER, 60_000);
    }

    @Test
    void updatesOwnLocationSuccessfully() throws Exception {
        when(locationService.updateLocation(eq("rider-1"), anyDouble(), anyDouble()))
                .thenReturn(Instant.parse("2026-12-23T10:00:00Z"));

        mockMvc.perform(post("/api/riders/rider-1/location")
                        .header("Authorization", "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":17.385,\"lng\":78.4867}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riderId").value("rider-1"))
                .andExpect(jsonPath("$.lat").value(17.385))
                .andExpect(jsonPath("$.lng").value(78.4867))
                .andExpect(jsonPath("$.online").value(true));

        verify(locationService).updateLocation("rider-1", 17.385, 78.4867);
    }

    @Test
    void rejectsInvalidLatitudeAndLongitude() throws Exception {
        mockMvc.perform(post("/api/riders/rider-1/location")
                        .header("Authorization", "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":95.0,\"lng\":78.4867}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/riders/rider-1/location")
                        .header("Authorization", "Bearer " + rider1Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":17.385,\"lng\":-181.0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

        verifyNoInteractions(locationService);
    }

    @Test
    void preventsUnauthorizedAndCrossRiderLocationUpdates() throws Exception {
        mockMvc.perform(post("/api/riders/rider-1/location")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":17.385,\"lng\":78.4867}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/riders/rider-1/location")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":17.385,\"lng\":78.4867}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/riders/rider-1/location")
                        .header("Authorization", "Bearer " + rider2Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"lat\":17.385,\"lng\":78.4867}"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(locationService);
    }
}
