package com.tomatolive.auth;

import com.tomatolive.common.ApiException;
import com.tomatolive.user.Role;
import com.tomatolive.user.User;
import com.tomatolive.user.UserProfileResponse;
import com.tomatolive.user.UserService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class AuthService {

    private final UserService userService;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserService userService, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.userService = userService;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        if (request.role() == Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_REGISTRATION_FORBIDDEN",
                    "Self-registration as ADMIN is not permitted");
        }

        if (userService.existsByEmail(request.email())) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS",
                    "An account with this email already exists");
        }

        String passwordHash = passwordEncoder.encode(request.password());
        User user = new User(
                UUID.randomUUID().toString(),
                request.email().trim().toLowerCase(),
                passwordHash,
                request.role(),
                request.fullName().trim()
        );

        try {
            User saved = userService.save(user);
            String token = jwtService.generateToken(saved);
            return AuthResponse.of(token, jwtService.getExpirationMs(), UserProfileResponse.from(saved));
        } catch (DataIntegrityViolationException ex) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_EXISTS",
                    "An account with this email already exists");
        }
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        User user = userService.findByEmailOrThrow(request.email().trim().toLowerCase());
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }

        String token = jwtService.generateToken(user);
        return AuthResponse.of(token, jwtService.getExpirationMs(), UserProfileResponse.from(user));
    }

    @Transactional(readOnly = true)
    public UserProfileResponse getCurrentUser(String userId) {
        return UserProfileResponse.from(userService.getById(userId));
    }
}
