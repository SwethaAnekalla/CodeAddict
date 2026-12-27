package com.codeaddict.auth.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codeaddict.auth.security.JwtAuthenticationFilter;
import com.codeaddict.auth.security.JwtCookieService;
import com.codeaddict.common.web.ApiErrorResponse;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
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
import org.springframework.context.annotation.Import;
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
        "jwt.expiration-ms=3600000"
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

    @BeforeEach
    void cleanUsers() {
        userRepository.deleteAll();
    }

    @Test
    void registerSuccessCreatesStudentWithoutAuthCookie() throws Exception {
        String email = uniqueEmail("register");
        String body = """
                {"name":"Alice","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":true}
                """.formatted(email);

        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/register"), csrf())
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
        assertErrorEnvelope(mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized()).andReturn(), "AUTHENTICATION_REQUIRED");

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

        mockMvc.perform(withCsrf(post("/api/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());

        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/register"), csrf())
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

        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/register"), csrf())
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
        MvcResult missingResult = mockMvc.perform(withCsrf(post("/api/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(missing))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode missingError = assertErrorEnvelope(missingResult, "VALIDATION_FAILED");
        assertThat(fieldMessages(missingError)).containsKey("privacyNoticeAccepted");

        String declined = """
                {"name":"Alice","email":"%s","password":"Passw0rd123","privacyNoticeAccepted":false}
                """.formatted(uniqueEmail("privacy-declined"));
        MvcResult declinedResult = mockMvc.perform(withCsrf(post("/api/auth/register"), csrf())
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

        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.expiresInMs").doesNotExist())
                .andReturn();

        String setCookie = jwtSetCookie(result);
        assertThat(setCookie).contains("HttpOnly").contains("SameSite=Lax").contains("Max-Age=3600");

        mockMvc.perform(get("/api/auth/me").cookie(new Cookie(JwtCookieService.COOKIE_NAME, cookieValue(setCookie))))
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

        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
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

        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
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

        mockMvc.perform(get("/api/auth/me").cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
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

        assertErrorEnvelope(mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized()).andReturn(), "AUTHENTICATION_REQUIRED");

        assertErrorEnvelope(mockMvc.perform(get("/api/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, "not-a-token")))
                .andExpect(status().isUnauthorized()).andReturn(), "AUTHENTICATION_REQUIRED");

        assertErrorEnvelope(mockMvc.perform(get("/api/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isUnauthorized()).andReturn(), "AUTHENTICATION_REQUIRED");
    }

    @Test
    void deactivatedUserIsBlockedBeforeTokenExpiry() throws Exception {
        String email = uniqueEmail("deactivated");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        User user = userRepository.findByEmail(email).orElseThrow();
        user.setStatus(UserStatus.DEACTIVATED);
        userRepository.saveAndFlush(user);

        assertErrorEnvelope(mockMvc.perform(get("/api/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isUnauthorized()).andReturn(), "AUTHENTICATION_REQUIRED");
    }

    @Test
    void logoutClearsCookieAndSubsequentUnauthenticatedRequestFails() throws Exception {
        String email = uniqueEmail("logout");
        register(email, "Passw0rd123");
        String token = loginAndGetCookie(email, "Passw0rd123");

        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/logout"), csrf())
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isNoContent())
                .andReturn();

        String setCookie = jwtSetCookie(result);
        assertThat(setCookie).contains("Max-Age=0").contains("HttpOnly").contains("SameSite=Lax");

        assertErrorEnvelope(mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized()).andReturn(), "AUTHENTICATION_REQUIRED");
    }

    @Test
    void csrfProtectionRejectsStateChangingRequestWithoutCustomHeader() throws Exception {
        String body = """
                {"email":"someone@example.com","password":"Passw0rd123"}
                """;

        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorEnvelope(result, "CSRF_FAILED");
    }

    @Test
    void csrfEndpointProvidesReadableCookieAndToken() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/auth/csrf"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.csrfToken").isString())
                .andReturn();

        Cookie csrfCookie = result.getResponse().getCookie("XSRF-TOKEN");
        assertThat(csrfCookie).isNotNull();
        assertThat(csrfCookie.isHttpOnly()).isFalse();
    }

    @Test
    void corsAllowsCredentialsAndCustomHeaderFromConfiguredOrigin() throws Exception {
        mockMvc.perform(options("/api/auth/login")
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
    void clientSuppliedRequestIdIsIgnored() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/auth/me")
                        .header(ApiErrorResponse.HEADER_NAME, "client-supplied-id"))
                .andExpect(status().isUnauthorized())
                .andReturn();

        JsonNode error = assertErrorEnvelope(result, "AUTHENTICATION_REQUIRED");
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
            MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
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
                assertThat(windowStart).isAfterOrEqualTo(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
            } else {
                assertThat(user.getFailedLoginWindowStart()).isEqualTo(windowStart);
            }
        }

        MvcResult lockedResult = mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        JsonNode lockedError = assertErrorEnvelope(lockedResult, "ACCOUNT_LOCKED");
        assertThat(lockedError.get("retry_after_seconds").asLong()).isBetween(890L, 900L);
        assertThat(lockedResult.getResponse().getHeader("Retry-After"))
                .isEqualTo(lockedError.get("retry_after_seconds").asText());
        assertThat(lockedError.has("fields")).isFalse();

        User lockedUser = userRepository.findByEmail(email).orElseThrow();
        assertThat(lockedUser.getFailedLoginCount()).isEqualTo(5);
        assertThat(lockedUser.getLockedUntil()).isNotNull().isAfter(LocalDateTime.now(ZoneOffset.UTC));

        String correctBody = """
                {"email":"%s","password":"Passw0rd123"}
                """.formatted(email);
        MvcResult stillLocked = mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(correctBody))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        assertErrorEnvelope(stillLocked, "ACCOUNT_LOCKED");
    }

    @Test
    void failedLoginWindowIsFixedAndNotRolling() throws Exception {
        String email = uniqueEmail("lockout-window");
        register(email, "Passw0rd123");
        String wrongBody = """
                {"email":"%s","password":"wrongpass1"}
                """.formatted(email);

        for (int attempt = 1; attempt <= 3; attempt++) {
            mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(status().isUnauthorized());
        }
        User firstWindow = userRepository.findByEmail(email).orElseThrow();
        LocalDateTime firstStartedAt = firstWindow.getFailedLoginWindowStart();
        assertThat(firstStartedAt).isNotNull();
        assertThat(firstWindow.getFailedLoginCount()).isEqualTo(3);

        firstWindow.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(20));
        userRepository.saveAndFlush(firstWindow);

        mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isUnauthorized());
        User afterFour = userRepository.findByEmail(email).orElseThrow();
        assertThat(afterFour.getFailedLoginWindowStart()).isEqualTo(firstStartedAt);
        assertThat(afterFour.getFailedLoginCount()).isEqualTo(4);

        User stale = userRepository.findByEmail(email).orElseThrow();
        LocalDateTime staleStart = stale.getFailedLoginWindowStart();
        stale.setFailedLoginWindowStart(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(11));
        userRepository.saveAndFlush(stale);

        mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isUnauthorized());
        User newWindow = userRepository.findByEmail(email).orElseThrow();
        assertThat(newWindow.getFailedLoginCount()).isEqualTo(1);
        assertThat(newWindow.getFailedLoginWindowStart())
                .isNotNull()
                .isAfter(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1))
                .isNotEqualTo(staleStart);

        for (int attempt = 2; attempt <= 4; attempt++) {
            mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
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
            mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(correctBody))
                .andExpect(status().isOk());
        User cleared = userRepository.findByEmail(email).orElseThrow();
        assertThat(cleared.getFailedLoginCount()).isZero();
        assertThat(cleared.getFailedLoginWindowStart()).isNull();
        assertThat(cleared.getLockedUntil()).isNull();

        for (int attempt = 1; attempt <= 5; attempt++) {
            mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                    .andExpect(attempt < 5 ? status().isUnauthorized() : status().isTooManyRequests());
        }
        User locked = userRepository.findByEmail(email).orElseThrow();
        locked.setLockedUntil(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        userRepository.saveAndFlush(locked);

        mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(wrongBody))
                .andExpect(status().isUnauthorized());
        User afterExpired = userRepository.findByEmail(email).orElseThrow();
        assertThat(afterExpired.getLockedUntil()).isNull();
        assertThat(afterExpired.getFailedLoginCount()).isEqualTo(1);
        assertThat(afterExpired.getFailedLoginWindowStart())
                .isAfter(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));

        mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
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
                    return mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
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
        MvcResult result = mockMvc.perform(get("/api/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email))
                .andReturn();
        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .matches("req_[0-9a-f]{32}");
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
        mockMvc.perform(withCsrf(post("/api/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }

    private String loginAndGetCookie(String email, String password) throws Exception {
        String body = """
                {"email":"%s","password":"%s"}
                """.formatted(email, password);
        MvcResult result = mockMvc.perform(withCsrf(post("/api/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn();
        return cookieValue(jwtSetCookie(result));
    }

    private Csrf csrf() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/auth/csrf"))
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
    }
}
