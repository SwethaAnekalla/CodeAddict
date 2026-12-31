package com.codeaddict.auth.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codeaddict.auth.security.JwtAuthenticationFilter;
import com.codeaddict.auth.security.JwtCookieService;
import com.codeaddict.auth.security.RateLimitFilter;
import com.codeaddict.auth.service.IpRateLimiter;
import com.codeaddict.auth.service.JwtService;
import com.codeaddict.common.util.MutableClock;
import com.codeaddict.common.web.ApiErrorResponse;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(properties = {
        "admin.email=",
        "admin.password=",
        "admin.name=",
        "jwt.secret=test-secret-key-at-least-32-chars-long",
        "jwt.expiration-ms=7200000"
})
@AutoConfigureMockMvc
@Testcontainers
@Import(AuthControllerIntegrationTest.TestOnlyController.class)
class AuthControllerIntegrationTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private IpRateLimiter rateLimiter;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private MutableClock testClock;

    @BeforeEach
    void cleanUsers() {
        rateLimiter.reset();
        testClock.reset(Instant.now());
        userRepository.deleteAll();
    }

    @Test
    void registerSuccessCreatesStudentWithoutAuthCookie() throws Exception {
        String email = uniqueEmail("register");
        String body = """
                {"name":"Alice","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(email);

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.displayName").value("Alice"))
                .andExpect(jsonPath("$.role").value("STUDENT"))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.tokenType").doesNotExist())
                .andExpect(jsonPath("$.id").isNumber())
                .andExpect(jsonPath("$.accountKey").isString())
                .andReturn();

        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .noneMatch(header -> header.startsWith(JwtCookieService.COOKIE_NAME + "="));
        assertErrorEnvelope(mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHENTICATED");

        User saved = userRepository.findByEmail(email).orElseThrow();
        assertThat(saved.getPasswordHash()).isNotEqualTo("Passw0rd123");
        assertThat(passwordEncoder.matches("Passw0rd123", saved.getPasswordHash())).isTrue();
        assertThat(saved.getRole()).isEqualTo(UserRole.STUDENT);
        assertThat(saved.getPrivacyAckAt())
                .isNotNull()
                .isAfterOrEqualTo(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        assertThat(saved.getFailedLoginWindowStart()).isNull();
        assertThat(loginAndGetCookie(email, "Passw0rd123")).isNotBlank();
    }

    @Test
    void registerRejectsDuplicateEmail() throws Exception {
        String email = uniqueEmail("dup");
        String body = """
                {"name":"Alice","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(email);

        mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andReturn();

        JsonNode error = assertErrorEnvelope(result, "DUPLICATE_EMAIL");
        assertThat(error.get("message").asText()).isEqualTo("An account with this email already exists");
        assertThat(error.has("fields")).isFalse();
    }

    @Test
    void registerRejectsInvalidPayload() throws Exception {
        String body = """
                {"name":"","email":"bad-email","password":"short","privacyNoticeAccepted":true}
                """;

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode error = assertErrorEnvelope(result, "VALIDATION_FAILED");
        assertThat(fieldMessages(error)).containsKeys("name", "email", "password");
        assertThat(error.get("message").asText())
                .isEqualTo(fieldMessages(error).values().iterator().next().asText());
    }

    @Test
    void registerRequiresPrivacyNoticeAcknowledgement() throws Exception {
        String missing = """
                {"name":"Alice","email":"%s","password":"Passw0rd123"}
                """.formatted(uniqueEmail("privacy-missing"));
        MvcResult missingResult = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(missing))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode missingError = assertErrorEnvelope(missingResult, "VALIDATION_FAILED");
        assertThat(fieldMessages(missingError)).containsKey("privacyNoticeAccepted");

        String declined = """
                {"name":"Alice","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":false}
                """.formatted(uniqueEmail("privacy-declined"));
        MvcResult declinedResult = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(declined))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode declinedError = assertErrorEnvelope(declinedResult, "VALIDATION_FAILED");
        assertThat(fieldMessages(declinedError)).containsKey("privacyNoticeAccepted");
    }

    @Test
    void loginSuccessSetsCookieAndNeverReturnsToken() throws Exception {
        String email = uniqueEmail("login");
        register(email, "Passw0rd123");

        String body = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(email);

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.expiresInMs").doesNotExist())
                .andReturn();

        String setCookie = jwtSetCookie(result);
        assertThat(setCookie).contains("HttpOnly").contains("SameSite=Lax").contains("Max-Age=7200");

        mockMvc.perform(get("/api/v1/auth/me").cookie(new Cookie(JwtCookieService.COOKIE_NAME, cookieValue(setCookie))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email));
    }

    @Test
    void loginRejectsInvalidCredentials() throws Exception {
        String email = uniqueEmail("badpw");
        register(email, "Passw0rd123");

        String body = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andReturn();

        JsonNode error = assertErrorEnvelope(result, "INVALID_CREDENTIALS");
        assertThat(error.get("message").asText()).isEqualTo("Invalid email or password");
    }

    @Test
    void loginRejectsUnknownEmail() throws Exception {
        String body = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(uniqueEmail("missing"));

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized())
                .andReturn();

        JsonNode error = assertErrorEnvelope(result, "INVALID_CREDENTIALS");
        assertThat(error.get("message").asText()).isEqualTo("Invalid email or password");
    }

    @Test
    void protectedEndpointRequiresValidJwtCookie() throws Exception {
        String email = uniqueEmail("me");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        mockMvc.perform(get("/api/v1/auth/me").cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.token").doesNotExist());
    }

    @Test
    void protectedEndpointRejectsMissingInvalidCookieAndBearerHeader() throws Exception {
        String email = uniqueEmail("nocookie");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        assertErrorEnvelope(mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHENTICATED");

        assertErrorEnvelope(mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, "not-a-token")))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHENTICATED");

        assertErrorEnvelope(mockMvc.perform(get("/api/v1/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHENTICATED");
    }

    @Test
    void deactivatedUserIsBlockedBeforeTokenExpiry() throws Exception {
        String email = uniqueEmail("deactivated");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        User user = userRepository.findByEmail(email).orElseThrow();
        user.setStatus(UserStatus.DEACTIVATED);
        userRepository.saveAndFlush(user);

        assertErrorEnvelope(mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHENTICATED");
    }

    @Test
    void logoutClearsCookieAndSubsequentUnauthenticatedRequestFails() throws Exception {
        String email = uniqueEmail("logout");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");
        assertThat(jwtService.parseAndValidate(token).getExpiration().toInstant())
                .isEqualTo(jwtService.parseAndValidate(token).getIssuedAt().toInstant().plus(Duration.ofHours(2)));

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/logout"), csrf())
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isNoContent())
                .andReturn();

        String setCookie = jwtSetCookie(result);
        assertThat(setCookie).contains("Max-Age=0").contains("HttpOnly").contains("SameSite=Lax");
        assertThat(result.getResponse().getContentAsString()).isEmpty();

        assertErrorEnvelope(mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHENTICATED");
    }

    @Test
    void loginSetsJwtCookieLifetimeMatchingTwoHourJwtExpiration() throws Exception {
        String email = uniqueEmail("cookie.lifetime");
        register(email, "Passw0rd123");
        String body = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(email);

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn();
        String setCookie = jwtSetCookie(result);
        String token = cookieValue(setCookie);
        assertThat(setCookie).contains("Max-Age=7200", "HttpOnly", "SameSite=Lax");
        assertThat(Duration.between(
                jwtService.parseAndValidate(token).getIssuedAt().toInstant(),
                jwtService.parseAndValidate(token).getExpiration().toInstant()))
                .isEqualTo(Duration.ofHours(2));
        assertThat(jwtService.getExpirationMs()).isEqualTo(Duration.ofHours(2).toMillis());
    }

    @Test
    void logoutWithoutAuthenticationReturns401Unauthenticated() throws Exception {
        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/logout"), csrf()))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertErrorEnvelope(result, "UNAUTHENTICATED");
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .noneMatch(header -> header.startsWith(JwtCookieService.COOKIE_NAME + "="));
    }

    @Test
    void logoutWithInvalidJwtReturns401Unauthenticated() throws Exception {
        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/logout"), csrf())
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, "not-a-token")))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertErrorEnvelope(result, "UNAUTHENTICATED");
    }

    @Test
    void logoutWithExpiredJwtReturns401Unauthenticated() throws Exception {
        String email = uniqueEmail("logout.expired");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        testClock.advance(Duration.ofHours(2).plusSeconds(1));

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/logout"), csrf())
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertErrorEnvelope(result, "UNAUTHENTICATED");
    }

    @Test
    void logoutWithDeactivatedUserReturns401Unauthenticated() throws Exception {
        String email = uniqueEmail("logout.deactivated");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");
        User user = userRepository.findByEmail(email).orElseThrow();
        user.setStatus(UserStatus.DEACTIVATED);
        userRepository.saveAndFlush(user);

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/logout"), csrf())
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertErrorEnvelope(result, "UNAUTHENTICATED");
    }

    @Test
    void logoutWithValidSessionRequiresCsrfToken() throws Exception {
        String email = uniqueEmail("logout.csrf");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        MvcResult result = mockMvc.perform(post("/api/v1/auth/logout")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorEnvelope(result, "CSRF_FAILED");
    }

    @Test
    void csrfProtectionRejectsStateChangingRequestWithoutCustomHeader() throws Exception {
        String body = """
                {"email":"someone@example.com","password":"Passw0rd123"}
                """;

        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorEnvelope(result, "CSRF_FAILED");
    }

    @Test
    void csrfEndpointProvidesReadableCookieAndToken() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/auth/csrf"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.csrfToken").isString())
                .andReturn();

        Cookie csrfCookie = result.getResponse().getCookie("XSRF-TOKEN");
        assertThat(csrfCookie).isNotNull();
        assertThat(csrfCookie.isHttpOnly()).isFalse();
    }

    @Test
    void corsAllowsCredentialsAndCustomHeaderFromConfiguredOrigin() throws Exception {
        mockMvc.perform(options("/api/v1/auth/login")
                        .header(HttpHeaders.ORIGIN, "http://localhost:5173")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type,x-xsrf-token"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
                        .isEqualTo("http://localhost:5173"))
                .andExpect(result -> assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS))
                        .isEqualTo("true"))
                .andExpect(result -> assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS))
                        .containsIgnoringCase("x-xsrf-token"))
                .andExpect(result -> assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS))
                        .containsIgnoringCase(ApiErrorResponse.HEADER_NAME));
    }

    @Test
    void corsExposesRetryAfterOnActualCrossOriginRateLimited429() throws Exception {
        String origin = "http://localhost:5173";
        String clientIp = "203.0.113.210";
        Csrf csrf = csrf();
        String body = "{\"email\":\"nobody@example.com\",\"password\":\"WrongPass123\"}";

        for (int attempt = 1; attempt <= 20; attempt++) {
            mockMvc.perform(withCsrf(withRemoteAddr(post(URI.create("/api/v1/auth/%6cogin")), clientIp), csrf)
                            .header(HttpHeaders.ORIGIN, origin)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized());
        }

        MvcResult limited = mockMvc.perform(
                        withCsrf(withRemoteAddr(post(URI.create("/api/v1/auth/%6cogin")), clientIp), csrf)
                                .header(HttpHeaders.ORIGIN, origin)
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        JsonNode limitedError = assertErrorEnvelope(limited, "RATE_LIMITED");
        String limitedRetryAfter = limited.getResponse().getHeader("Retry-After");
        assertThat(limitedRetryAfter).isNotBlank()
                .isEqualTo(Long.toString(limitedError.get("retry_after_seconds").asLong()));
        assertCrossOriginRetryHeaders(limited, origin);

        mockMvc.perform(withCsrf(withRemoteAddr(post("/api/v1/auth/login"), clientIp), csrf)
                        .header(HttpHeaders.ORIGIN, origin)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void corsExposesRetryAfterOnActualCrossOriginAccountLocked429() throws Exception {
        String origin = "http://localhost:5173";
        String clientIp = "203.0.113.211";
        String email = uniqueEmail("cors-lock");
        register(email, "Passw0rd123");
        Csrf csrf = csrf();
        String body = "{\"email\":\"" + email + "\",\"password\":\"WrongPass123\"}";

        for (int attempt = 1; attempt <= 4; attempt++) {
            mockMvc.perform(withCsrf(withRemoteAddr(post("/api/v1/auth/login"), clientIp), csrf)
                            .header(HttpHeaders.ORIGIN, origin)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized());
        }

        MvcResult locked = mockMvc.perform(
                        withCsrf(withRemoteAddr(post("/api/v1/auth/login"), clientIp), csrf)
                                .header(HttpHeaders.ORIGIN, origin)
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        JsonNode lockedError = assertErrorEnvelope(locked, "ACCOUNT_LOCKED");
        assertThat(lockedError.get("retry_after_seconds").asLong()).isEqualTo(900L);
        assertThat(locked.getResponse().getHeader("Retry-After")).isEqualTo("900");
        assertCrossOriginRetryHeaders(locked, origin);
    }

    @Test
    void encodedAuthPathsShareRateLimitsThroughFullSecurityChain() throws Exception {
        String clientIp = "203.0.113.212";
        Csrf csrf = csrf();
        String loginBody = "{\"email\":\"nobody@example.com\",\"password\":\"WrongPass123\"}";
        String[] encodedLogins = {
                "/api/v1/auth/%6cogin", "/api/v1/auth/l%6fgin", "/api/v1/auth/lo%67in"
        };
        for (int i = 0; i < 20; i++) {
            mockMvc.perform(withCsrf(withRemoteAddr(post(URI.create(encodedLogins[i % 3])), clientIp), csrf)
                            .contentType(MediaType.APPLICATION_JSON).content(loginBody))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
        }
        mockMvc.perform(withCsrf(withRemoteAddr(post(URI.create("/api/v1/auth/%6Cogin")), clientIp), csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(loginBody))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        String otherIp = "203.0.113.213";
        String[] encodedRegisters = {
                "/api/v1/auth/registe%72", "/api/v1/auth/%72egister", "/api/v1/auth/r%65gister"
        };
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(withCsrf(withRemoteAddr(post(URI.create(encodedRegisters[i % 3])), otherIp), csrf)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"User\",\"email\":\"" + uniqueEmail("enc-mvc-" + i)
                                    + "\",\"password\":\"Passw0rd123\",\"privacyNoticeAccepted\":true}"))
                    .andExpect(status().isCreated());
        }
        mockMvc.perform(withCsrf(withRemoteAddr(post(URI.create("/api/v1/auth/reg%69ster")), otherIp), csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"User\",\"email\":\"" + uniqueEmail("enc-mvc-sixth")
                                + "\",\"password\":\"Passw0rd123\",\"privacyNoticeAccepted\":true}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));
    }

    private static void assertCrossOriginRetryHeaders(MvcResult result, String origin) {
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(origin);
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS))
                .containsIgnoringCase("Retry-After")
                .containsIgnoringCase(ApiErrorResponse.HEADER_NAME);
    }

    @Test
    void clientSuppliedRequestIdIsIgnored() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/auth/me")
                        .header(ApiErrorResponse.HEADER_NAME, "client-supplied-id"))
                .andExpect(status().isUnauthorized())
                .andReturn();

        JsonNode error = assertErrorEnvelope(result, "UNAUTHENTICATED");
        assertThat(error.get("request_id").asText()).isNotEqualTo("client-supplied-id");
    }

    @Test
    void notFoundUsesStandardEnvelope() throws Exception {
        String email = uniqueEmail("notfound");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        MvcResult result = mockMvc.perform(get("/api/does-not-exist")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isNotFound())
                .andReturn();

        assertErrorEnvelope(result, "NOT_FOUND");
    }

    @Test
    void authorizationDeniedUsesAccessDeniedEnvelope() throws Exception {
        String email = uniqueEmail("forbidden");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        MvcResult result = mockMvc.perform(get("/test-only/forbidden")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorEnvelope(result, "ACCESS_DENIED");
    }

    @Test
    void fiveFailedLoginsWithinTenMinutesLockAccountForFifteenMinutes() throws Exception {
        String email = uniqueEmail("lockout");
        register(email, "Passw0rd123");
        String body = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);

        LocalDateTime windowStart = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            JsonNode error = assertErrorEnvelope(result, "INVALID_CREDENTIALS");
            assertThat(error.get("message").asText()).isEqualTo("Invalid email or password");
            assertThat(result.getResponse().getHeader("Retry-After")).isNull();
            User user = userRepository.findByEmail(email).orElseThrow();
            assertThat(user.getFailedLoginCount()).isEqualTo(attempt);
            assertThat(user.getLockedUntil()).isNull();
            assertThat(user.getFailedLoginWindowStart()).isNotNull();
            if (windowStart == null) {
                windowStart = user.getFailedLoginWindowStart();
                assertThat(windowStart).isEqualTo(LocalDateTime.now(testClock));
            } else {
                assertThat(user.getFailedLoginWindowStart()).isEqualTo(windowStart);
            }
        }

        MvcResult lockedResult = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        JsonNode lockedError = assertErrorEnvelope(lockedResult, "ACCOUNT_LOCKED");
        assertThat(lockedError.get("retry_after_seconds").asLong()).isEqualTo(900L);
        assertThat(lockedResult.getResponse().getHeader("Retry-After")).isEqualTo("900");
        assertThat(lockedError.has("fields")).isFalse();

        User lockedUser = userRepository.findByEmail(email).orElseThrow();
        assertThat(lockedUser.getFailedLoginCount()).isEqualTo(5);
        assertThat(lockedUser.getLockedUntil()).isEqualTo(LocalDateTime.now(testClock).plusMinutes(15));

        String correctBody = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(email);
        testClock.advance(Duration.ofMinutes(5));
        MvcResult stillLocked = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(correctBody))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        JsonNode stillLockedError = assertErrorEnvelope(stillLocked, "ACCOUNT_LOCKED");
        assertThat(stillLockedError.get("retry_after_seconds").asLong()).isEqualTo(600L);
        assertThat(stillLocked.getResponse().getHeader("Retry-After")).isEqualTo("600");
        User unchangedLock = userRepository.findByEmail(email).orElseThrow();
        assertThat(unchangedLock.getLockedUntil()).isEqualTo(lockedUser.getLockedUntil());
    }

    @Test
    void failedLoginWindowIsFixedAndNotRolling() throws Exception {
        String email = uniqueEmail("lockout-window");
        register(email, "Passw0rd123");
        String wrongBody = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);

        for (int attempt = 1; attempt <= 3; attempt++) {
            mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(status().isUnauthorized());
        }
        User firstWindow = userRepository.findByEmail(email).orElseThrow();
        LocalDateTime firstStartedAt = firstWindow.getFailedLoginWindowStart();
        assertThat(firstStartedAt).isNotNull().isEqualTo(LocalDateTime.now(testClock));
        assertThat(firstWindow.getFailedLoginCount()).isEqualTo(3);

        testClock.advance(Duration.ofMinutes(4));
        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isUnauthorized());
        User afterFour = userRepository.findByEmail(email).orElseThrow();
        assertThat(afterFour.getFailedLoginWindowStart()).isEqualTo(firstStartedAt);
        assertThat(afterFour.getFailedLoginCount()).isEqualTo(4);

        testClock.advance(Duration.ofMinutes(7));
        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isUnauthorized());
        User newWindow = userRepository.findByEmail(email).orElseThrow();
        assertThat(newWindow.getFailedLoginCount()).isEqualTo(1);
        assertThat(newWindow.getFailedLoginWindowStart())
                .isEqualTo(LocalDateTime.now(testClock))
                .isNotEqualTo(firstStartedAt);

        for (int attempt = 2; attempt <= 4; attempt++) {
            mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void successfulLoginAndExpiredLockClearFailureWindow() throws Exception {
        String email = uniqueEmail("lockout-clear");
        register(email, "Passw0rd123");
        String wrongBody = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);
        String correctBody = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(email);

        for (int attempt = 1; attempt <= 4; attempt++) {
            mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(correctBody))
                .andExpect(status().isOk());
        User cleared = userRepository.findByEmail(email).orElseThrow();
        assertThat(cleared.getFailedLoginCount()).isZero();
        assertThat(cleared.getFailedLoginWindowStart()).isNull();
        assertThat(cleared.getLockedUntil()).isNull();

        for (int attempt = 1; attempt <= 5; attempt++) {
            mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(attempt < 5 ? status().isUnauthorized() : status().isTooManyRequests());
        }
        User locked = userRepository.findByEmail(email).orElseThrow();
        locked.setLockedUntil(LocalDateTime.now(testClock).minusSeconds(1));
        userRepository.saveAndFlush(locked);

        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isUnauthorized());
        User afterExpired = userRepository.findByEmail(email).orElseThrow();
        assertThat(afterExpired.getLockedUntil()).isNull();
        assertThat(afterExpired.getFailedLoginCount()).isEqualTo(1);
        assertThat(afterExpired.getFailedLoginWindowStart())
                .isEqualTo(LocalDateTime.now(testClock));

        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(correctBody))
                .andExpect(status().isOk());
        User finalUser = userRepository.findByEmail(email).orElseThrow();
        assertThat(finalUser.getFailedLoginCount()).isZero();
        assertThat(finalUser.getFailedLoginWindowStart()).isNull();
    }

    @Test
    void concurrentFailedLoginsCannotBypassLockout() throws Exception {
        String email = uniqueEmail("lockout-concurrent");
        register(email, "Passw0rd123");
        String wrongBody = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                                    .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                            .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            int unauthorized = 0;
            int tooMany = 0;
            for (Future<Integer> future : futures) {
                int status = future.get(30, TimeUnit.SECONDS);
                if (status == 401) {
                    unauthorized++;
                } else if (status == 429) {
                    tooMany++;
                } else {
                    throw new AssertionError("Unexpected status " + status);
                }
            }
            assertThat(unauthorized).isEqualTo(4);
            assertThat(tooMany).isEqualTo(4);
            User user = userRepository.findByEmail(email).orElseThrow();
            assertThat(user.getFailedLoginCount()).isEqualTo(5);
            assertThat(user.getLockedUntil()).isNotNull().isAfter(LocalDateTime.now(ZoneOffset.UTC));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentBurstAcrossLockThresholdLocksExactlyOnceWithoutExtendingLock() throws Exception {
        String email = uniqueEmail("lockout-burst");
        String password = "Passw0rd123";
        register(email, password);
        String wrongBody = "{\"email\":\"" + email + "\",\"password\":\"WrongPass1\"}";
        Csrf csrf = csrf();

        int total = 25;
        ExecutorService pool = Executors.newFixedThreadPool(total);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                final String ip = "10.30.0." + (i + 1);
                futures.add(pool.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    MvcResult result = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                                    .contentType(MediaType.APPLICATION_JSON).content(wrongBody), csrf), ip))
                            .andReturn();
                    return result.getResponse().getStatus() + ":"
                            + objectMapper.readTree(result.getResponse().getContentAsString())
                                    .at("/error/code").asText("");
                }));
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> future : futures) {
                outcomes.add(future.get(60, TimeUnit.SECONDS));
            }

            assertThat(outcomes.stream().filter("401:INVALID_CREDENTIALS"::equals).count())
                    .as("outcomes=%s", outcomes).isEqualTo(4);
            assertThat(outcomes.stream().filter("429:ACCOUNT_LOCKED"::equals).count())
                    .as("outcomes=%s", outcomes).isEqualTo(21);

            User lockedUser = userRepository.findByEmail(email).orElseThrow();
            assertThat(lockedUser.getFailedLoginCount()).isEqualTo(5);
            assertThat(lockedUser.getFailedLoginWindowStart()).isNull();
            LocalDateTime lockedUntil = lockedUser.getLockedUntil();
            assertThat(lockedUntil).isNotNull();

            for (int i = 1; i <= 4; i++) {
                mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                                .contentType(MediaType.APPLICATION_JSON).content(wrongBody), csrf),
                                "10.30.1." + i))
                        .andExpect(status().isTooManyRequests())
                        .andExpect(jsonPath("$.error.code").value("ACCOUNT_LOCKED"));
            }

            User afterExtraAttempts = userRepository.findByEmail(email).orElseThrow();
            assertThat(afterExtraAttempts.getFailedLoginCount()).isEqualTo(5);
            assertThat(afterExtraAttempts.getLockedUntil()).isEqualTo(lockedUntil);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentSuccessfulLoginsClearFailureWindowWithoutLostUpdates() throws Exception {
        String email = uniqueEmail("concurrent-success");
        String password = "Passw0rd123";
        register(email, password);
        String wrongBody = "{\"email\":\"" + email + "\",\"password\":\"WrongPass1\"}";
        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody), csrf()), "10.31.0.100"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody), csrf()), "10.31.0.101"))
                .andExpect(status().isUnauthorized());
        assertThat(userRepository.findByEmail(email).orElseThrow().getFailedLoginCount()).isEqualTo(2);

        String goodBody = "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
        Csrf csrf = csrf();
        int total = 12;
        ExecutorService pool = Executors.newFixedThreadPool(total);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                final String ip = "10.31.1." + (i + 1);
                futures.add(pool.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    MvcResult result = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                                    .contentType(MediaType.APPLICATION_JSON).content(goodBody), csrf), ip))
                            .andReturn();
                    String setCookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
                    return result.getResponse().getStatus() == 200
                            && setCookie != null && setCookie.startsWith(JwtCookieService.COOKIE_NAME + "=");
                }));
            }
            start.countDown();
            for (Future<Boolean> future : futures) {
                assertThat(future.get(60, TimeUnit.SECONDS)).isTrue();
            }

            User user = userRepository.findByEmail(email).orElseThrow();
            assertThat(user.getFailedLoginCount()).isZero();
            assertThat(user.getFailedLoginWindowStart()).isNull();
            assertThat(user.getLockedUntil()).isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentFailuresAcrossMultipleAccountsRemainIsolatedPerAccount() throws Exception {
        int accounts = 6;
        int perAccount = 7;
        Csrf csrf = csrf();
        List<String> emails = new ArrayList<>();
        for (int a = 0; a < accounts; a++) {
            String email = uniqueEmail("lockout-iso-" + a);
            String body = """
                    {"name":"Test User","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                    """.formatted(email);
            mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/register"), csrf),
                            "10.32.200." + (a + 1))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isCreated());
            emails.add(email);
        }
        int total = accounts * perAccount;
        ExecutorService pool = Executors.newFixedThreadPool(total);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int a = 0; a < accounts; a++) {
                for (int i = 0; i < perAccount; i++) {
                    final int accountIndex = a;
                    final String email = emails.get(a);
                    final String ip = "10.32." + a + "." + (i + 1);
                    futures.add(pool.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        String body = "{\"email\":\"" + email + "\",\"password\":\"WrongPass1\"}";
                        MvcResult result = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                                        .contentType(MediaType.APPLICATION_JSON).content(body), csrf), ip))
                                .andReturn();
                        String code = result.getResponse().getStatus() == 200 ? "OK"
                                : objectMapper.readTree(result.getResponse().getContentAsString())
                                        .at("/error/code").asText("");
                        return accountIndex + "|" + result.getResponse().getStatus() + ":" + code;
                    }));
                }
            }
            start.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> future : futures) {
                outcomes.add(future.get(60, TimeUnit.SECONDS));
            }

            for (int a = 0; a < accounts; a++) {
                String prefix = a + "|";
                List<String> accountOutcomes = outcomes.stream()
                        .filter(s -> s.startsWith(prefix))
                        .map(s -> s.substring(prefix.length()))
                        .toList();
                assertThat(accountOutcomes).hasSize(perAccount);
                assertThat(accountOutcomes.stream().filter("401:INVALID_CREDENTIALS"::equals).count())
                        .as("account %d outcomes=%s", a, accountOutcomes).isEqualTo(4);
                assertThat(accountOutcomes.stream().filter("429:ACCOUNT_LOCKED"::equals).count())
                        .as("account %d outcomes=%s", a, accountOutcomes).isEqualTo(3);

                User locked = userRepository.findByEmail(emails.get(a)).orElseThrow();
                assertThat(locked.getFailedLoginCount()).isEqualTo(5);
                assertThat(locked.getLockedUntil()).isNotNull();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void jwtFilterRegistrationIsDisabled() {
        assertThat(applicationContext.getBeanNamesForType(JwtAuthenticationFilter.class)).hasSize(1);
        assertThat(applicationContext.getBeansOfType(FilterRegistrationBean.class).values())
                .filteredOn(registration -> registration.getFilter() instanceof JwtAuthenticationFilter)
                .singleElement()
                .satisfies(registration -> assertThat(registration.isEnabled()).isFalse());
    }

    @Test
    void jwtFilterRunsBeforeAuthorizationAndJwtAuthenticationStillWorks() throws Exception {
        SecurityFilterChain chain = applicationContext.getBean(SecurityFilterChain.class);
        List<Filter> filters = ((DefaultSecurityFilterChain) chain).getFilters();
        int jwtIndex = -1;
        for (int i = 0; i < filters.size(); i++) {
            if (filters.get(i) instanceof JwtAuthenticationFilter) {
                jwtIndex = i;
                break;
            }
        }
        assertThat(jwtIndex).isGreaterThanOrEqualTo(0);
        int csrfIndex = filters.stream()
                .filter(CsrfFilter.class::isInstance)
                .findFirst()
                .map(filters::indexOf)
                .orElseThrow();
        int authorizationIndex = filters.stream()
                .filter(AuthorizationFilter.class::isInstance)
                .findFirst()
                .map(filters::indexOf)
                .orElseThrow();
        assertThat(jwtIndex).isGreaterThan(csrfIndex);
        assertThat(jwtIndex).isLessThan(authorizationIndex);

        String email = uniqueEmail("order");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");
        MvcResult result = mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andReturn();
        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .matches("req_[0-9a-f]{32}");
    }

    @Test
    void accountLockoutExpiresAfterFifteenMinutesUsingClock() throws Exception {
        String email = uniqueEmail("lock-expire");
        register(email, "Passw0rd123");
        String wrongBody = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);
        String correctBody = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(email);

        for (int attempt = 1; attempt <= 5; attempt++) {
            mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(attempt < 5 ? status().isUnauthorized() : status().isTooManyRequests());
        }

        testClock.advance(Duration.ofMinutes(14).plusSeconds(59));
        MvcResult earlyResult = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(correctBody))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        assertThat(assertErrorEnvelope(earlyResult, "ACCOUNT_LOCKED")
                .get("retry_after_seconds").asLong()).isEqualTo(1L);
        assertThat(earlyResult.getResponse().getHeader("Retry-After")).isEqualTo("1");

        testClock.advance(Duration.ofSeconds(1));
        MvcResult unlocked = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(correctBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andReturn();
        assertThat(jwtSetCookie(unlocked)).isNotBlank();
        User user = userRepository.findByEmail(email).orElseThrow();
        assertThat(user.getLockedUntil()).isNull();
        assertThat(user.getFailedLoginCount()).isZero();
        assertThat(user.getFailedLoginWindowStart()).isNull();
    }

    @Test
    void failuresAfterTenMinuteWindowStartFreshCounterThroughApi() throws Exception {
        String email = uniqueEmail("window-fresh");
        register(email, "Passw0rd123");
        String wrongBody = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);

        for (int attempt = 1; attempt <= 4; attempt++) {
            mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(status().isUnauthorized());
        }
        testClock.advance(Duration.ofMinutes(10));
        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isUnauthorized());
        User afterReset = userRepository.findByEmail(email).orElseThrow();
        assertThat(afterReset.getFailedLoginCount()).isEqualTo(1);
        assertThat(afterReset.getLockedUntil()).isNull();
        assertThat(afterReset.getFailedLoginWindowStart()).isEqualTo(LocalDateTime.now(testClock));
    }

    @Test
    void unknownEmailReturnsIdenticalInvalidCredentialsResponseAndNeverLocks() throws Exception {
        String knownEmail = uniqueEmail("timing-known");
        String unknownEmail = uniqueEmail("timing-unknown");
        register(knownEmail, "Passw0rd123");

        MvcResult knownWrong = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + knownEmail + "\",\"password\":\"WrongPass123\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn();
        JsonNode knownError = assertErrorEnvelope(knownWrong, "INVALID_CREDENTIALS");

        for (int i = 1; i <= 6; i++) {
            MvcResult unknownResult = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"email\":\"" + unknownEmail + "\",\"password\":\"Passw0rd123\"}"))
                    .andExpect(status().isUnauthorized())
                    .andReturn();
            JsonNode unknownError = assertErrorEnvelope(unknownResult, "INVALID_CREDENTIALS");
            assertThat(unknownError.get("message").asText()).isEqualTo(knownError.get("message").asText());
            assertThat(unknownResult.getResponse().getHeader("Retry-After"))
                    .isEqualTo(knownWrong.getResponse().getHeader("Retry-After"));
            assertThat(unknownError.has("retry_after_seconds"))
                    .isEqualTo(knownError.has("retry_after_seconds"));
        }

        assertThat(userRepository.findByEmail(unknownEmail)).isEmpty();
        assertThat(userRepository.findByEmail(knownEmail).orElseThrow().getFailedLoginCount()).isEqualTo(1);
    }

    @Test
    void loginRateLimitBlocksTwentyFirstPerIpIgnoresSpoofedXffAndResetsAfterWindow() throws Exception {
        String blockedIp = "203.0.113.101";
        String otherIp = "203.0.113.102";
        String unknownEmail = uniqueEmail("rl-login");
        String body = """
                {"email":"%s","password":"WrongPass123"}
                """.formatted(unknownEmail);

        for (int i = 1; i <= 20; i++) {
            mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login"), csrf()), blockedIp)
                            .header("X-Forwarded-For", "10.0.0." + i + ", 198.51.100." + i)
                            .header("X-Real-IP", "10.1.0." + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
        }

        MvcResult limited = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login"), csrf()), blockedIp)
                        .header("X-Forwarded-For", "10.99.99.99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        JsonNode limitedError = assertErrorEnvelope(limited, "RATE_LIMITED");
        long retryAfter = limitedError.get("retry_after_seconds").asLong();
        assertThat(retryAfter).isBetween(1L, 60L);
        assertThat(limited.getResponse().getHeader("Retry-After")).isEqualTo(Long.toString(retryAfter));

        mockMvc.perform(withRemoteAddr(post("/api/v1/auth/login"), blockedIp)
                        .header("X-Forwarded-For", "10.88.88.88")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{malformed-json"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login"), csrf()), otherIp)
                        .header("X-Forwarded-For", "10.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));

        mockMvc.perform(get("/api/v1/auth/csrf")
                        .with(request -> {
                            request.setRemoteAddr(blockedIp);
                            return request;
                        }))
                .andExpect(status().isOk());

        testClock.advance(Duration.ofMinutes(1));
        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login"), csrf()), blockedIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void registrationRateLimitBlocksSixthAttemptPerIpBeforeValidationOrPersistence() throws Exception {
        String limitedIp = "198.51.100.201";
        String otherIp = "198.51.100.202";
        String firstEmail = null;

        for (int i = 1; i <= 5; i++) {
            String email = "rl-reg-" + i + "-" + UUID.randomUUID() + "@example.com";
            if (firstEmail == null) {
                firstEmail = email;
            }
            String body = """
                    {"name":"User %d","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                    """.formatted(i, email);
            mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/register"), csrf()), limitedIp)
                            .header("X-Forwarded-For", "192.0.2." + i)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isCreated());
            assertThat(userRepository.existsByEmail(email)).isTrue();
        }

        String sixthEmail = "rl-reg-sixth-" + UUID.randomUUID() + "@example.com";
        String sixthBody = """
                {"name":"Sixth User","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(sixthEmail);
        MvcResult sixth = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/register"), csrf()), limitedIp)
                        .header("X-Forwarded-For", "192.0.2.99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sixthBody))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        JsonNode sixthError = assertErrorEnvelope(sixth, "RATE_LIMITED");
        long retryAfter = sixthError.get("retry_after_seconds").asLong();
        assertThat(retryAfter).isBetween(1L, 3600L);
        assertThat(sixth.getResponse().getHeader("Retry-After")).isEqualTo(Long.toString(retryAfter));
        assertThat(userRepository.existsByEmail(sixthEmail)).isFalse();

        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/register"), csrf()), limitedIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\",\"password\":\"x\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

        String loginBody = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(firstEmail);
        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login"), csrf()), limitedIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody))
                .andExpect(status().isOk());

        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/register"), csrf()), otherIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(sixthBody))
                .andExpect(status().isCreated());
        assertThat(userRepository.existsByEmail(sixthEmail)).isTrue();

        testClock.advance(Duration.ofHours(1));
        String afterHourEmail = "rl-reg-after-" + UUID.randomUUID() + "@example.com";
        String afterHourBody = """
                {"name":"After Hour","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(afterHourEmail);
        mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/register"), csrf()), limitedIp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(afterHourBody))
                .andExpect(status().isCreated());
    }

    @Test
    void loginWithUnknownJsonFieldReturns400WithoutAuthenticatingOrCountingFailure() throws Exception {
        String email = uniqueEmail("login-extra");
        register(email, "Passw0rd123");

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"Passw0rd123","role":"ADMIN","rememberMe":true}
                                """.formatted(email)))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertErrorEnvelope(result, "VALIDATION_FAILED");
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                .noneMatch(header -> header.startsWith(JwtCookieService.COOKIE_NAME + "="));
        assertThat(userRepository.findByEmail(email).orElseThrow().getFailedLoginCount()).isZero();

        mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"%s","password":"Passw0rd123"}
                                """.formatted(email)))
                .andExpect(status().isOk());

        MvcResult missingFields = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(fieldMessages(assertErrorEnvelope(missingFields, "VALIDATION_FAILED")))
                .containsKeys("email", "password");
    }

    @Test
    void registerWithUnknownJsonFieldReturns400AndPersistsNothingWhileNormalValidationWorks() throws Exception {
        String email = uniqueEmail("reg-extra");
        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Eve","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true,"role":"ADMIN","extra":"yes"}
                                """.formatted(email)))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertErrorEnvelope(result, "VALIDATION_FAILED");
        assertThat(userRepository.existsByEmail(email)).isFalse();

        MvcResult invalid = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"","email":"not-an-email","password":"short","privacyNoticeAccepted":true}
                                """))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(fieldMessages(assertErrorEnvelope(invalid, "VALIDATION_FAILED")))
                .containsKeys("name", "email", "password");
        assertThat(objectMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isTrue();
    }

    @Test
    void authEndpointsAreMappedUnderApiV1AndLegacyPathsAreNotMapped() throws Exception {
        String email = uniqueEmail("v1-routes");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");
        Cookie jwtCookie = new Cookie(JwtCookieService.COOKIE_NAME, token);
        Csrf csrf = csrf();

        mockMvc.perform(get("/api/v1/auth/me").cookie(jwtCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email));

        assertErrorEnvelope(mockMvc.perform(withCsrf(post("/api/auth/login"), csrf).cookie(jwtCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isNotFound()).andReturn(), "NOT_FOUND");

        assertErrorEnvelope(mockMvc.perform(withCsrf(post("/api/auth/register"), csrf).cookie(jwtCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound()).andReturn(), "NOT_FOUND");

        assertErrorEnvelope(mockMvc.perform(get("/api/auth/me").cookie(jwtCookie))
                .andExpect(status().isNotFound()).andReturn(), "NOT_FOUND");
        assertErrorEnvelope(mockMvc.perform(get("/api/auth/csrf").cookie(jwtCookie))
                .andExpect(status().isNotFound()).andReturn(), "NOT_FOUND");
        assertErrorEnvelope(mockMvc.perform(withCsrf(post("/api/auth/logout"), csrf).cookie(jwtCookie))
                .andExpect(status().isNotFound()).andReturn(), "NOT_FOUND");

        assertErrorEnvelope(mockMvc.perform(withCsrf(post("/api/auth/login"), csrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHENTICATED");

        mockMvc.perform(withCsrf(post("/api/v1/auth/logout"), csrf).cookie(jwtCookie))
                .andExpect(status().isNoContent());
    }

    @Test
    void rateLimitFilterIsDisabledInServletRegistrationAndRunsBeforeCsrf() {
        assertThat(applicationContext.getBeanNamesForType(RateLimitFilter.class)).hasSize(1);
        assertThat(applicationContext.getBeansOfType(FilterRegistrationBean.class).values())
                .filteredOn(registration -> registration.getFilter() instanceof RateLimitFilter)
                .singleElement()
                .satisfies(registration -> assertThat(registration.isEnabled()).isFalse());

        SecurityFilterChain chain = applicationContext.getBean(SecurityFilterChain.class);
        List<Filter> filters = ((DefaultSecurityFilterChain) chain).getFilters();
        int rateLimitIndex = -1;
        for (int i = 0; i < filters.size(); i++) {
            if (filters.get(i) instanceof RateLimitFilter) {
                rateLimitIndex = i;
                break;
            }
        }
        int csrfIndex = filters.stream()
                .filter(CsrfFilter.class::isInstance)
                .findFirst()
                .map(filters::indexOf)
                .orElseThrow();
        assertThat(rateLimitIndex).isGreaterThanOrEqualTo(0).isLessThan(csrfIndex);
    }

    @Test
    void loginRateLimitCountsCsrfFailuresBeforeCsrfRejection() throws Exception {
        String clientIp = "203.0.113.221";
        String body = "{\"email\":\"csrf-rl@example.com\",\"password\":\"WrongPass123\"}";

        for (int attempt = 1; attempt <= 20; attempt++) {
            mockMvc.perform(withRemoteAddr(post("/api/v1/auth/login"), clientIp)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("CSRF_FAILED"));
        }

        MvcResult limited = mockMvc.perform(withRemoteAddr(post("/api/v1/auth/login"), clientIp)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        assertThat(assertErrorEnvelope(limited, "RATE_LIMITED")
                .get("retry_after_seconds").asLong()).isBetween(1L, 60L);
        assertThat(limited.getResponse().getHeader("Retry-After")).isNotBlank();
    }

    @Test
    void concurrentRegistrationsOfSameEmailCreateOnlyOneAccount() throws Exception {
        String email = uniqueEmail("register-race");
        String body = """
                {"name":"Race User","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(email);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final String ip = "203.0.113." + (20 + i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/register"), csrf()), ip)
                                    .contentType(MediaType.APPLICATION_JSON).content(body))
                            .andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            int created = 0;
            int conflicts = 0;
            for (Future<Integer> future : futures) {
                int status = future.get(30, TimeUnit.SECONDS);
                if (status == 201) {
                    created++;
                } else if (status == 409) {
                    conflicts++;
                } else {
                    throw new AssertionError("Unexpected status " + status);
                }
            }
            assertThat(created).isEqualTo(1);
            assertThat(conflicts).isEqualTo(threads - 1);
            assertThat(userRepository.findByEmail(email)).isPresent();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void deactivatedLockedAccountReturnsGenericInvalidCredentials() throws Exception {
        String email = uniqueEmail("deactivated-locked");
        register(email, "Passw0rd123");
        String wrongBody = "{\"email\":\"" + email + "\",\"password\":\"WrongPass123\"}";
        for (int attempt = 1; attempt <= 5; attempt++) {
            mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login"), csrf()), "203.0.113.222")
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(attempt < 5 ? status().isUnauthorized() : status().isTooManyRequests());
        }
        User user = userRepository.findByEmail(email).orElseThrow();
        assertThat(user.getLockedUntil()).isNotNull();
        user.setStatus(UserStatus.DEACTIVATED);
        userRepository.saveAndFlush(user);

        MvcResult result = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login"), csrf()),
                        "203.0.113.222")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(assertErrorEnvelope(result, "INVALID_CREDENTIALS")
                .get("message").asText()).isEqualTo("Invalid email or password");
        assertThat(result.getResponse().getHeader("Retry-After")).isNull();
    }

    @Test
    void unsupportedMethodAndMediaTypeReturn405And415EnvelopesNot500() throws Exception {
        MvcResult getLogin = mockMvc.perform(get("/api/v1/auth/login"))
                .andExpect(status().isMethodNotAllowed())
                .andReturn();
        assertErrorEnvelope(getLogin, "METHOD_NOT_ALLOWED");
        assertThat(getLogin.getResponse().getHeader("Allow")).contains("POST");

        MvcResult putLogin = mockMvc.perform(withCsrf(put("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"), csrf()))
                .andExpect(status().isMethodNotAllowed())
                .andReturn();
        assertErrorEnvelope(putLogin, "METHOD_NOT_ALLOWED");
        assertThat(putLogin.getResponse().getHeader("Allow")).contains("POST");

        MvcResult plainTextLogin = mockMvc.perform(withCsrf(post("/api/v1/auth/login")
                        .contentType(MediaType.TEXT_PLAIN).content("email=plain@example.com"), csrf()))
                .andExpect(status().isUnsupportedMediaType())
                .andReturn();
        assertErrorEnvelope(plainTextLogin, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void expiredJwtCookieOnMeReturns401UnauthenticatedThroughHttpChain() throws Exception {
        String email = uniqueEmail("expired.cookie");
        String password = "Passw0rd123";
        register(email, password);
        String token = loginAndGetCookie(email, password);

        mockMvc.perform(get("/api/v1/auth/me").cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isOk());

        testClock.advance(Duration.ofHours(2).plusSeconds(1));

        MvcResult expired = mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertErrorEnvelope(expired, "UNAUTHENTICATED");
    }

    @Test
    void loginOverHttpsSetsSecureJwtCookieAndPlainHttpDoesNot() throws Exception {
        String email = uniqueEmail("secure.cookie");
        String password = "Passw0rd123";
        register(email, password);

        MvcResult httpLogin = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(jwtSetCookie(httpLogin)).contains("HttpOnly", "SameSite=Lax").doesNotContain("Secure");

        MvcResult httpsLogin = mockMvc.perform(withCsrf(post("/api/v1/auth/login").secure(true), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(jwtSetCookie(httpsLogin)).contains("HttpOnly", "Secure", "SameSite=Lax");
    }

    @Test
    void loginRejectsOversizedEmailAndPasswordWithFieldErrors() throws Exception {
        String longEmail = "a".repeat(243) + "@example.com";
        MvcResult emailResult = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + longEmail + "\",\"password\":\"Passw0rd123\"}"), csrf()),
                "203.0.113.51"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(fieldMessages(assertErrorEnvelope(emailResult, "VALIDATION_FAILED"))).containsKey("email");

        MvcResult passwordResult = mockMvc.perform(withRemoteAddr(withCsrf(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"size@example.com\",\"password\":\"" + "p".repeat(129) + "\"}"), csrf()),
                "203.0.113.52"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(fieldMessages(assertErrorEnvelope(passwordResult, "VALIDATION_FAILED"))).containsKey("password");
    }

    private static MockHttpServletRequestBuilder withRemoteAddr(MockHttpServletRequestBuilder builder, String ip) {
        return builder.with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    private JsonNode assertErrorEnvelope(MvcResult result, String expectedCode) throws Exception {
        String header = result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME);
        assertThat(result.getResponse().getHeaders(ApiErrorResponse.HEADER_NAME)).hasSize(1);
        assertThat(header).matches("req_[0-9a-f]{32}");

        String bodyText = result.getResponse().getContentAsString();
        JsonNode body = objectMapper.readTree(bodyText);
        assertThat(body.size()).isEqualTo(1);
        JsonNode error = body.get("error");
        assertThat(error).isNotNull();
        assertThat(error.get("code").asText()).isEqualTo(expectedCode);
        assertThat(error.get("message").asText()).isNotBlank();
        assertThat(error.get("request_id").asText()).isEqualTo(header);
        assertThat(bodyText).doesNotContain("timestamp", "stack_trace", "SQLException", "SELECT ",
                "at com.codeaddict", "java.lang");
        return error;
    }

    private static Map<String, JsonNode> fieldMessages(JsonNode error) {
        Map<String, JsonNode> messages = new LinkedHashMap<>();
        for (JsonNode field : error.get("fields")) {
            messages.put(field.get("field").asText(), field.get("message"));
        }
        return messages;
    }

    private void register(String email, String password) throws Exception {
        String body = """
                {"name":"Test User","email":"%s","password":"%s","privacyNoticeAccepted":true}
                """.formatted(email, password);
        mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }

    private String loginAndGetCookie(String email, String password) throws Exception {
        String body = """
                {"email":"%s","password":"%s"}
                """.formatted(email, password);
        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn();
        return cookieValue(jwtSetCookie(result));
    }

    private Csrf csrf() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/auth/csrf"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = objectMapper.readTree(result.getResponse().getContentAsString());
        Cookie cookie = result.getResponse().getCookie("XSRF-TOKEN");
        assertThat(cookie).isNotNull();
        return new Csrf(cookie.getValue(), json.get("csrfToken").asText());
    }

    private static MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder builder, Csrf csrf) {
        return builder.cookie(new Cookie("XSRF-TOKEN", csrf.cookie()))
                .header("X-XSRF-TOKEN", csrf.token());
    }

    private static String jwtSetCookie(MvcResult result) {
        return result.getResponse().getHeaders(HttpHeaders.SET_COOKIE).stream()
                .filter(header -> header.startsWith(JwtCookieService.COOKIE_NAME + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing JWT cookie"));
    }

    private static String cookieValue(String setCookieHeader) {
        return setCookieHeader.substring((JwtCookieService.COOKIE_NAME + "=").length(),
                setCookieHeader.indexOf(';'));
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "." + UUID.randomUUID() + "@example.com";
    }

    private record Csrf(String cookie, String token) {
    }

    @TestConfiguration
    @RestController
    static class TestOnlyController {

        @GetMapping("/test-only/forbidden")
        void forbidden() {
            throw new AccessDeniedException("not allowed");
        }

        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.now());
        }
    }
}
