package com.codeaddict.auth.service;

import com.codeaddict.auth.config.JwtProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Locale;
import java.util.Set;
import javax.crypto.SecretKey;
import org.springframework.stereotype.Service;

@Service
public class JwtService {

    public static final String EXAMPLE_PLACEHOLDER = "REPLACE_WITH_YOUR_OWN_RANDOM_SECRET_AT_LEAST_32_CHARS";

    private static final Set<String> BLOCKED_SECRETS = Set.of(
            EXAMPLE_PLACEHOLDER.toLowerCase(Locale.ROOT),
            "change_me_to_a_long_random_secret_at_least_32_chars"
    );

    private final JwtProperties properties;
    private final SecretKey key;

    public JwtService(JwtProperties properties) {
        this.properties = properties;
        String secret = properties.getSecret() == null ? "" : properties.getSecret().trim();
        if (secret.isBlank() || secret.length() < 32) {
            throw new IllegalStateException("JWT_SECRET must be configured with at least 32 characters");
        }
        if (BLOCKED_SECRETS.contains(secret.toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException("JWT_SECRET must be replaced with your own random secret");
        }
        if (properties.getExpirationMs() <= 0) {
            throw new IllegalStateException("JWT_EXPIRATION_MS must be positive");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    }

    public String generateToken(Long userId, String email, String role) {
        Instant now = Instant.now();
        Instant expiry = now.plusMillis(properties.getExpirationMs());
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("email", email)
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(expiry))
                .signWith(key)
                .compact();
    }

    public Claims parseAndValidate(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public long getExpirationMs() {
        return properties.getExpirationMs();
    }
}
