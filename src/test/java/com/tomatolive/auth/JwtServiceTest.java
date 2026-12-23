package com.tomatolive.auth;

import com.tomatolive.common.ApiException;
import com.tomatolive.config.AppProperties;
import com.tomatolive.user.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private JwtService jwtService;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("test-jwt-secret-key-at-least-32-bytes-long", 60_000),
                new AppProperties.Payment("whsec_test", 300),
                new AppProperties.Eval(false),
                new AppProperties.Dispatch(5.0, 15.0, 30, 5),
                new AppProperties.Location(60),
                new AppProperties.Eta(25.0, 10, 60),
                new AppProperties.Ai("", "")
        );
        jwtService = new JwtService(props);
    }

    @Test
    void generatesAndValidatesTokenWithUserIdAndRole() {
        String token = jwtService.generateToken("user-123", "alice@example.com", Role.RIDER, 60_000);

        AuthUserPrincipal principal = jwtService.parseAndValidate(token);

        assertThat(principal.getUserId()).isEqualTo("user-123");
        assertThat(principal.getEmail()).isEqualTo("alice@example.com");
        assertThat(principal.getRole()).isEqualTo(Role.RIDER);
    }

    @Test
    void rejectsExpiredToken() {
        String expiredToken = jwtService.generateToken("user-123", "alice@example.com", Role.CUSTOMER, -1_000);

        assertThatThrownBy(() -> jwtService.parseAndValidate(expiredToken))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(apiEx.getErrorCode()).isEqualTo("TOKEN_EXPIRED");
                });
    }

    @Test
    void rejectsTamperedToken() {
        String token = jwtService.generateToken("user-123", "alice@example.com", Role.CUSTOMER, 60_000);
        String tampered = token.substring(0, token.length() - 4) + "xxxx";

        assertThatThrownBy(() -> jwtService.parseAndValidate(tampered))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
                    assertThat(apiEx.getErrorCode()).isEqualTo("INVALID_TOKEN");
                });
    }
}
