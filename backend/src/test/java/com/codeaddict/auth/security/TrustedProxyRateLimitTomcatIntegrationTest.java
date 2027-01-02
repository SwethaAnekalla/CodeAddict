package com.codeaddict.auth.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.codeaddict.auth.service.IpRateLimiter;
import com.codeaddict.user.persistence.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "admin.email=",
        "admin.password=",
        "admin.name=",
        "jwt.secret=test-secret-key-at-least-32-chars-long",
        "jwt.expiration-ms=7200000",
        "app.lockout.max-attempts=5",
        "app.lockout.window=10m",
        "app.lockout.duration=15m",
        "app.rate-limit.login-max-requests=20",
        "app.rate-limit.login-window=1m",
        "app.rate-limit.register-max-requests=5",
        "app.rate-limit.register-window=1h",
        "app.rate-limit.trusted-proxies=127.0.0.1"
})
@Testcontainers
class TrustedProxyRateLimitTomcatIntegrationTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private IpRateLimiter rateLimiter;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void cleanState() {
        rateLimiter.reset();
        userRepository.deleteAll();
    }

    @Test
    void nonEmptyTrustedProxiesKeyLimitsOnRightmostUntrustedXffHopAndIgnoreSpoofedPrefix() throws Exception {
        Csrf csrf = csrf();
        URI loginUri = URI.create("http://127.0.0.1:" + port + "/api/v1/auth/login");
        String body = "{\"email\":\"nobody@example.com\",\"password\":\"WrongPass123\"}";

        for (int i = 1; i <= 20; i++) {
            HttpHeaders headers = jsonHeaders(csrf);
            headers.set("X-Forwarded-For", "10.10.10." + i + ", 203.0.113.50");
            headers.set("X-Real-IP", "192.0.2." + i);
            ResponseEntity<String> response =
                    restTemplate.exchange(loginUri, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
            assertThat(response.getStatusCode().value()).as("request %d", i).isEqualTo(401);
        }

        HttpHeaders blockedHeaders = jsonHeaders(csrf);
        blockedHeaders.set("X-Forwarded-For", "203.0.113.200, 203.0.113.50");
        blockedHeaders.set("X-Real-IP", "198.51.100.99");
        ResponseEntity<String> blocked =
                restTemplate.exchange(loginUri, HttpMethod.POST, new HttpEntity<>(body, blockedHeaders), String.class);
        assertThat(blocked.getStatusCode().value()).isEqualTo(429);
        assertThat(objectMapper.readTree(blocked.getBody()).at("/error/code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(blocked.getHeaders().getFirst("Retry-After")).isNotBlank();

        HttpHeaders otherClientHeaders = jsonHeaders(csrf);
        otherClientHeaders.set("X-Forwarded-For", "203.0.113.51");
        ResponseEntity<String> otherClient =
                restTemplate.exchange(loginUri, HttpMethod.POST, new HttpEntity<>(body, otherClientHeaders), String.class);
        assertThat(otherClient.getStatusCode().value()).isEqualTo(401);
    }

    private HttpHeaders jsonHeaders(Csrf csrf) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, "XSRF-TOKEN=" + csrf.cookie());
        headers.set("X-XSRF-TOKEN", csrf.token());
        return headers;
    }

    private Csrf csrf() throws Exception {
        ResponseEntity<String> response =
                restTemplate.exchange(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/csrf"),
                        HttpMethod.GET, HttpEntity.EMPTY, String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String xsrfCookie = setCookies.stream()
                .filter(line -> line.startsWith("XSRF-TOKEN="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing XSRF-TOKEN Set-Cookie header"));
        String cookieValue = xsrfCookie.substring("XSRF-TOKEN=".length(), xsrfCookie.indexOf(';'));
        String token = objectMapper.readTree(response.getBody()).get("csrfToken").asText();
        return new Csrf(cookieValue, token);
    }

    private record Csrf(String cookie, String token) {
    }
}
