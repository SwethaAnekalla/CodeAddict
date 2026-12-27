package com.codeaddict.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codeaddict.auth.config.JwtProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.Test;

class JwtServiceTest {

    @Test
    void generatesAndValidatesToken() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("test-secret-key-at-least-32-chars-long");
        properties.setExpirationMs(3600000L);
        JwtService jwtService = new JwtService(properties);

        String token = jwtService.generateToken(42L, "user@example.com", "STUDENT");
        Claims claims = jwtService.parseAndValidate(token);

        assertThat(claims.getSubject()).isEqualTo("42");
        assertThat(claims.get("email", String.class)).isEqualTo("user@example.com");
        assertThat(claims.get("role", String.class)).isEqualTo("STUDENT");
        assertThat(claims.getExpiration()).isNotNull();
    }

    @Test
    void rejectsInvalidToken() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("test-secret-key-at-least-32-chars-long");
        properties.setExpirationMs(3600000L);
        JwtService jwtService = new JwtService(properties);

        assertThatThrownBy(() -> jwtService.parseAndValidate("not-a-jwt"))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("test-secret-key-at-least-32-chars-long");
        properties.setExpirationMs(1000L);
        JwtService jwtService = new JwtService(properties);

        String token = jwtService.generateToken(1L, "u@example.com", "STUDENT");
        Thread.sleep(1200L);

        assertThatThrownBy(() -> jwtService.parseAndValidate(token))
                .isInstanceOf(ExpiredJwtException.class);
    }

    @Test
    void rejectsZeroExpiration() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("test-secret-key-at-least-32-chars-long");
        properties.setExpirationMs(0L);

        assertThatThrownBy(() -> new JwtService(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT_EXPIRATION_MS must be positive");
    }

    @Test
    void rejectsNegativeExpiration() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("test-secret-key-at-least-32-chars-long");
        properties.setExpirationMs(-1000L);

        assertThatThrownBy(() -> new JwtService(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT_EXPIRATION_MS must be positive");
    }

    @Test
    void rejectsMissingOrShortSecret() {
        for (String secret : new String[] {null, "", "   ", "short"}) {
            JwtProperties properties = new JwtProperties();
            properties.setSecret(secret);
            assertThatThrownBy(() -> new JwtService(properties))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("JWT_SECRET must be configured with at least 32 characters")
                    .satisfies(ex -> {
                        if (secret != null && !secret.isBlank()) {
                            assertThat(ex.getMessage()).doesNotContain(secret.trim());
                        }
                    });
        }
    }

    @Test
    void rejectsExamplePlaceholderSecrets() {
        for (String secret : new String[] {
                JwtService.EXAMPLE_PLACEHOLDER,
                "change_me_to_a_long_random_secret_at_least_32_chars"
        }) {
            JwtProperties properties = new JwtProperties();
            properties.setSecret(secret);
            assertThatThrownBy(() -> new JwtService(properties))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("JWT_SECRET must be replaced with your own random secret")
                    .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(secret));
        }
    }

    @Test
    void acceptsValidSecret() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("a-unique-test-signing-key-with-40-characters");
        properties.setExpirationMs(3600000L);
        JwtService jwtService = new JwtService(properties);

        String token = jwtService.generateToken(7L, "valid@example.com", "STUDENT");

        assertThat(jwtService.parseAndValidate(token).getSubject()).isEqualTo("7");
    }
}
