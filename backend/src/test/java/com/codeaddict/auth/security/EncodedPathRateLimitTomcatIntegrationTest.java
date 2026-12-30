package com.codeaddict.auth.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.codeaddict.auth.service.IpRateLimiter;
import com.codeaddict.user.persistence.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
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
        "jwt.expiration-ms=3600000",
        "app.lockout.max-attempts=5",
        "app.lockout.window=10m",
        "app.lockout.duration=15m",
        "app.rate-limit.login-max-requests=20",
        "app.rate-limit.login-window=1m",
        "app.rate-limit.register-max-requests=5",
        "app.rate-limit.register-window=1h",
        "app.cors.allowed-origins=http://localhost:5173"
})
@Testcontainers
class EncodedPathRateLimitTomcatIntegrationTest {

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
    void encodedLoginPathsAreRateLimitedOnRealTomcatAndShareBucketWithPlainPath() throws Exception {
        Csrf csrf = csrf();
        String baseUrl = "http://127.0.0.1:" + port;
        String[] encodedPaths = {
                "/api/v1/auth/%6cogin",
                "/api/v1/auth/l%6fgin",
                "/api/v1/auth/lo%67in",
                "/api/v1/auth/logi%6e",
                "/api/v1/auth/%6Cogin"
        };
        String body = "{\"email\":\"nobody@example.com\",\"password\":\"WrongPass123\"}";

        for (int i = 0; i < 20; i++) {
            ResponseEntity<String> response = post(baseUrl + encodedPaths[i % encodedPaths.length], body, csrf, null);
            assertThat(response.getStatusCode().value()).as("request %d", i + 1).isEqualTo(401);
            assertThat(errorCode(response)).isEqualTo("INVALID_CREDENTIALS");
        }

        ResponseEntity<String> twentyFirstEncoded =
                post(baseUrl + "/api/v1/auth/%6Cogin", body, csrf, "http://localhost:5173");
        assertThat(twentyFirstEncoded.getStatusCode().value()).isEqualTo(429);
        assertThat(errorCode(twentyFirstEncoded)).isEqualTo("RATE_LIMITED");
        JsonNode error = objectMapper.readTree(twentyFirstEncoded.getBody()).get("error");
        String retryAfter = twentyFirstEncoded.getHeaders().getFirst("Retry-After");
        assertThat(retryAfter).isEqualTo(Long.toString(error.get("retry_after_seconds").asLong()));
        assertThat(twentyFirstEncoded.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
                .isEqualTo("http://localhost:5173");
        assertThat(twentyFirstEncoded.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS))
                .containsIgnoringCase("Retry-After");

        ResponseEntity<String> twentyFirstPlain =
                post(baseUrl + "/api/v1/auth/login", body, csrf, null);
        assertThat(twentyFirstPlain.getStatusCode().value()).isEqualTo(429);
        assertThat(errorCode(twentyFirstPlain)).isEqualTo("RATE_LIMITED");
    }

    @Test
    void encodedRegisterPathsAreRateLimitedOnRealTomcatAndPersistOnlyFirstFive() throws Exception {
        Csrf csrf = csrf();
        String baseUrl = "http://127.0.0.1:" + port;
        String[] encodedPaths = {
                "/api/v1/auth/registe%72",
                "/api/v1/auth/%72egister",
                "/api/v1/auth/r%65gister",
                "/api/v1/auth/reg%69ster",
                "/api/v1/auth/regist%65r"
        };

        for (int i = 0; i < 5; i++) {
            String email = "tomcat-encoded-" + i + "@example.com";
            ResponseEntity<String> response =
                    post(baseUrl + encodedPaths[i], registerBody(email), csrf, null);
            assertThat(response.getStatusCode().value()).as("register %d", i + 1).isEqualTo(201);
            assertThat(userRepository.existsByEmail(email)).isTrue();
        }

        String sixthEmail = "tomcat-encoded-sixth@example.com";
        ResponseEntity<String> sixth =
                post(baseUrl + "/api/v1/auth/registe%72", registerBody(sixthEmail), csrf, null);
        assertThat(sixth.getStatusCode().value()).isEqualTo(429);
        assertThat(errorCode(sixth)).isEqualTo("RATE_LIMITED");
        assertThat(sixth.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(userRepository.existsByEmail(sixthEmail)).isFalse();

        ResponseEntity<String> plainSixth =
                post(baseUrl + "/api/v1/auth/register", registerBody("tomcat-plain-sixth@example.com"), csrf, null);
        assertThat(plainSixth.getStatusCode().value()).isEqualTo(429);
        assertThat(userRepository.count()).isEqualTo(5L);
    }

    private ResponseEntity<String> post(String url, String body, Csrf csrf, String origin) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, "XSRF-TOKEN=" + csrf.cookie());
        headers.set("X-XSRF-TOKEN", csrf.token());
        if (origin != null) {
            headers.set(HttpHeaders.ORIGIN, origin);
        }
        return restTemplate.exchange(URI.create(url), HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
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

    private String errorCode(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody()).at("/error/code").asText();
    }

    private static String registerBody(String email) {
        return """
                {"name":"Valid User","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(email);
    }

    private record Csrf(String cookie, String token) {
    }
}
