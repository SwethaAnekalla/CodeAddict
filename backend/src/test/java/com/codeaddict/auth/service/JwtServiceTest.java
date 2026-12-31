package com.codeaddict.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codeaddict.auth.config.JwtProperties;
import com.codeaddict.common.util.MutableClock;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;

class JwtServiceTest {

    private static final Instant START = Instant.parse("2026-01-01T12:00:00Z");
    private static final long TWO_HOURS_MS = Duration.ofHours(2).toMillis();

    private JwtProperties properties(String secret, long expirationMs) {
        JwtProperties properties = new JwtProperties();
        properties.setSecret(secret);
        properties.setExpirationMs(expirationMs);
        return properties;
    }

    @Test
    void generatesAndParsesTokenWithExpectedClaims() {
        MutableClock clock = new MutableClock(START);
        JwtService jwtService = new JwtService(
                properties("test-secret-key-at-least-32-chars-long", TWO_HOURS_MS), clock);

        String token = jwtService.generateToken(42L, "user@example.com", "STUDENT");
        Claims claims = jwtService.parseAndValidate(token);

        assertThat(claims.getSubject()).isEqualTo("42");
        assertThat(claims.get("email", String.class)).isEqualTo("user@example.com");
        assertThat(claims.get("role", String.class)).isEqualTo("STUDENT");
        assertThat(claims.getIssuedAt()).isEqualTo(Date.from(START));
        assertThat(claims.getExpiration()).isEqualTo(Date.from(START.plusMillis(TWO_HOURS_MS)));
        assertThat(Duration.between(claims.getIssuedAt().toInstant(), claims.getExpiration().toInstant()))
                .isEqualTo(Duration.ofHours(2));
        assertThat(jwtService.getExpirationMs()).isEqualTo(TWO_HOURS_MS);
        assertThat(new JwtProperties().getExpirationMs()).isEqualTo(TWO_HOURS_MS);
    }

    @Test
    void usesInjectedClockForIssuedAtAndExpiration() {
        MutableClock clock = new MutableClock(START);
        JwtService jwtService = new JwtService(
                properties("test-secret-key-at-least-32-chars-long", TWO_HOURS_MS), clock);

        clock.advance(Duration.ofMinutes(15));
        String token = jwtService.generateToken(7L, "clock@example.com", "ADMIN");
        Claims claims = jwtService.parseAndValidate(token);

        assertThat(claims.getIssuedAt()).isEqualTo(Date.from(START.plus(Duration.ofMinutes(15))));
        assertThat(claims.getExpiration())
                .isEqualTo(Date.from(START.plus(Duration.ofMinutes(15)).plusMillis(TWO_HOURS_MS)));
    }

    @Test
    void rejectsExpiredTokenUsingClockWithoutSleeping() {
        MutableClock clock = new MutableClock(START);
        JwtService jwtService = new JwtService(
                properties("test-secret-key-at-least-32-chars-long", 1000L), clock);

        String token = jwtService.generateToken(42L, "user@example.com", "STUDENT");
        assertThat(jwtService.parseAndValidate(token).getSubject()).isEqualTo("42");

        clock.advance(Duration.ofMillis(1001L));
        assertThatThrownBy(() -> jwtService.parseAndValidate(token))
                .isInstanceOf(ExpiredJwtException.class);
    }

    @Test
    void rejectsTamperedPayload() {
        JwtService jwtService = new JwtService(
                properties("test-secret-key-at-least-32-chars-long", TWO_HOURS_MS), new MutableClock(START));
        String token = jwtService.generateToken(42L, "user@example.com", "STUDENT");
        String[] parts = token.split("\\.");
        String tampered = parts[0] + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"99\"}".getBytes(StandardCharsets.UTF_8)) + "." + parts[2];

        assertThatThrownBy(() -> jwtService.parseAndValidate(tampered)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsTokenSignedWithDifferentSecret() {
        JwtService first = new JwtService(
                properties("first-secret-key-at-least-32-chars-long-1", TWO_HOURS_MS), new MutableClock(START));
        JwtService second = new JwtService(
                properties("second-secret-key-at-least-32-chars-long-2", TWO_HOURS_MS), new MutableClock(START));

        String token = first.generateToken(1L, "user@example.com", "STUDENT");
        assertThatThrownBy(() -> second.parseAndValidate(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void alwaysSignsWithHs256For32To64ByteSecrets() {
        for (int length : new int[]{32, 40, 48, 64}) {
            String secret = "k".repeat(length);
            JwtService jwtService = new JwtService(
                    properties(secret, TWO_HOURS_MS), new MutableClock(START));

            String token = jwtService.generateToken(42L, "alg@example.com", "STUDENT");
            String headerJson = new String(
                    Base64.getUrlDecoder().decode(token.split("\\.")[0]), StandardCharsets.UTF_8);

            assertThat(headerJson).contains("\"alg\":\"HS256\"");
            SecretKey key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
            assertThat(Jwts.parser().verifyWith(key).clock(() -> Date.from(START)).build()
                    .parseSignedClaims(token).getHeader().getAlgorithm()).isEqualTo("HS256");
            assertThat(jwtService.parseAndValidate(token).getSubject()).isEqualTo("42");
        }
    }

    @Test
    void rejectsHs384TokenEvenWhenSignatureIsValidForKey() {
        String secret = "s".repeat(48);
        MutableClock clock = new MutableClock(START);
        JwtService jwtService = new JwtService(properties(secret, TWO_HOURS_MS), clock);
        SecretKey key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));

        String token = Jwts.builder()
                .subject("42")
                .claim("email", "hs384@example.com")
                .claim("role", "STUDENT")
                .issuedAt(Date.from(START))
                .expiration(Date.from(START.plusSeconds(3600)))
                .signWith(key, Jwts.SIG.HS384)
                .compact();

        assertThat(Jwts.parser().verifyWith(key).clock(() -> Date.from(START)).build()
                .parseSignedClaims(token).getPayload().getSubject()).isEqualTo("42");
        assertThatThrownBy(() -> jwtService.parseAndValidate(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsHs512TokenEvenWhenSignatureIsValidForKey() {
        String secret = "s".repeat(64);
        MutableClock clock = new MutableClock(START);
        JwtService jwtService = new JwtService(properties(secret, TWO_HOURS_MS), clock);
        SecretKey key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));

        String token = Jwts.builder()
                .subject("42")
                .claim("email", "hs512@example.com")
                .claim("role", "STUDENT")
                .issuedAt(Date.from(START))
                .expiration(Date.from(START.plusSeconds(3600)))
                .signWith(key, Jwts.SIG.HS512)
                .compact();

        assertThatThrownBy(() -> jwtService.parseAndValidate(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsShortSecretAtConstruction() {
        assertThatThrownBy(() -> new JwtService(
                properties("too-short", TWO_HOURS_MS), new MutableClock(START)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsNonPositiveExpirationAtConstruction() {
        assertThatThrownBy(() -> new JwtService(
                properties("test-secret-key-at-least-32-chars-long", 0L), new MutableClock(START)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsBlankToken() {
        JwtService jwtService = new JwtService(
                properties("test-secret-key-at-least-32-chars-long", TWO_HOURS_MS), new MutableClock(START));
        assertThatThrownBy(() -> jwtService.parseAndValidate("   "))
                .isInstanceOfAny(JwtException.class, IllegalArgumentException.class);
    }
}
