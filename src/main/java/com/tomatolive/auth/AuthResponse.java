package com.tomatolive.auth;

import com.tomatolive.user.UserProfileResponse;

public record AuthResponse(
        String accessToken,
        String tokenType,
        long expiresInMs,
        UserProfileResponse user
) {
    public static AuthResponse of(String accessToken, long expiresInMs, UserProfileResponse user) {
        return new AuthResponse(accessToken, "Bearer", expiresInMs, user);
    }
}
