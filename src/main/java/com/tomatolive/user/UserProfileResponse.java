package com.tomatolive.user;

import java.time.Instant;

/**
 * Public user profile DTO. Never exposes passwordHash.
 */
public record UserProfileResponse(
        String id,
        String fullName,
        String email,
        Role role,
        Instant createdAt
) {
    public static UserProfileResponse from(User user) {
        return new UserProfileResponse(
                user.getId(),
                user.getFullName(),
                user.getEmail(),
                user.getRole(),
                user.getCreatedAt()
        );
    }
}
