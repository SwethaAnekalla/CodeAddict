package com.codeaddict.auth.service;

import com.codeaddict.auth.web.dto.UserResponse;

public record AuthResult(UserResponse user, String token, long expiresInMs, Long retryAfterSeconds) {

    public AuthResult(UserResponse user, String token, long expiresInMs) {
        this(user, token, expiresInMs, null);
    }

    public static AuthResult failedCredentials() {
        return new AuthResult(null, null, 0L, null);
    }

    public static AuthResult locked(long retryAfterSeconds) {
        return new AuthResult(null, null, 0L, retryAfterSeconds);
    }
}
