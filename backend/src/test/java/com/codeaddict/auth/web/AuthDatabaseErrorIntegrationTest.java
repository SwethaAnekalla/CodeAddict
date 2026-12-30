package com.codeaddict.auth.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codeaddict.auth.security.JwtCookieService;
import com.codeaddict.auth.service.IpRateLimiter;
import com.codeaddict.auth.service.JwtService;
import com.codeaddict.common.web.ApiErrorResponse;
import com.codeaddict.user.persistence.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.CannotCreateTransactionException;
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
class AuthDatabaseErrorIntegrationTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private IpRateLimiter rateLimiter;

    @MockitoBean
    private UserRepository userRepository;

    @BeforeEach
    void resetState() {
        rateLimiter.reset();
        SecurityContextHolder.clearContext();
    }

    private static CannotGetJdbcConnectionException dbDown() {
        return new CannotGetJdbcConnectionException(
                "Failed to obtain JDBC Connection to jdbc:mysql://db.internal:3306/codeaddict",
                new SQLException("Access denied password=hunter2secret at com.mysql.cj.jdbc.Client"));
    }

    private static CannotCreateTransactionException txDown() {
        return new CannotCreateTransactionException(
                "Could not open JDBC Connection for transaction jdbc:mysql://db.internal:3306/codeaddict",
                new SQLException("Communications link failure password=hunter2secret"));
    }

    @Test
    void loginDatabaseOutageReturns503EnvelopeWithoutSqlOrInternalDetails() throws Exception {
        when(userRepository.findByEmailForUpdate(anyString())).thenThrow(dbDown());
        when(userRepository.findByEmail(anyString())).thenThrow(dbDown());

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/login"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"student@example.com\",\"password\":\"Passw0rd123\"}"))
                .andExpect(status().isServiceUnavailable())
                .andReturn();

        assertEnvelopeAndNoSqlDetails(result);
        SecurityContextHolder.clearContext();
    }

    @Test
    void registerPreCheckOutageReturns503AndNeverSavesUser() throws Exception {
        when(userRepository.existsByEmail(anyString())).thenThrow(dbDown());

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Test User\",\"email\":\"student@example.com\","
                                + "\"password\":\"Passw0rd123\",\"privacyNoticeAccepted\":true}"))
                .andExpect(status().isServiceUnavailable())
                .andReturn();

        assertEnvelopeAndNoSqlDetails(result);
        verify(userRepository, never()).saveAndFlush(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void registerSaveOutageReturns503InsteadOf409Or500() throws Exception {
        when(userRepository.existsByEmail(anyString())).thenReturn(false);
        when(userRepository.saveAndFlush(org.mockito.ArgumentMatchers.any())).thenThrow(dbDown());

        MvcResult result = mockMvc.perform(withCsrf(post("/api/v1/auth/register"), csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Test User\",\"email\":\"student@example.com\","
                                + "\"password\":\"Passw0rd123\",\"privacyNoticeAccepted\":true}"))
                .andExpect(status().isServiceUnavailable())
                .andReturn();

        assertEnvelopeAndNoSqlDetails(result);
    }

    @Test
    void jwtFilterDatabaseOutageOnMeReturns503EnvelopeInsteadOfErrorDispatchJson() throws Exception {
        when(userRepository.findById(42L)).thenThrow(dbDown(), txDown());
        String token = jwtService.generateToken(42L, "student@example.com", "STUDENT");

        MvcResult resourceFailure = mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isServiceUnavailable())
                .andReturn();
        assertEnvelopeAndNoSqlDetails(resourceFailure);

        MvcResult txFailure = mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(new Cookie(JwtCookieService.COOKIE_NAME, token)))
                .andExpect(status().isServiceUnavailable())
                .andReturn();
        assertEnvelopeAndNoSqlDetails(txFailure);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private void assertEnvelopeAndNoSqlDetails(MvcResult result) throws Exception {
        String bodyText = result.getResponse().getContentAsString();
        String requestIdHeader = result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME);
        assertThat(result.getResponse().getHeaders(ApiErrorResponse.HEADER_NAME)).hasSize(1);
        assertThat(requestIdHeader).matches("req_[0-9a-f]{32}");

        JsonNode root = objectMapper.readTree(bodyText);
        assertThat(root.size()).isEqualTo(1);
        JsonNode error = root.get("error");
        assertThat(error).isNotNull();
        assertThat(error.get("code").asText()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(error.get("message").asText()).isNotBlank();
        assertThat(error.get("request_id").asText()).isEqualTo(requestIdHeader);
        assertThat(root.has("timestamp")).isFalse();
        assertThat(root.has("path")).isFalse();

        assertThat(bodyText).doesNotContain(
                "jdbc:mysql", "db.internal", "hunter2secret", "password=", "SQLException",
                "CannotGetJdbcConnectionException", "CannotCreateTransactionException", "at ", "stackTrace");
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

    private record Csrf(String cookie, String token) {
    }
}
