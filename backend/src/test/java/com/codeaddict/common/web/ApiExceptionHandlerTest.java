package com.codeaddict.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.codeaddict.auth.service.AccountLockedException;
import com.codeaddict.auth.web.ApiExceptionHandler;
import com.codeaddict.auth.web.dto.LoginRequest;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

class ApiExceptionHandlerTest {

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new TestOnlyController())
                .setControllerAdvice(new ApiExceptionHandler(new ObjectMapper()))
                .addFilters(new RequestIdFilter())
                .build();
    }

    @Test
    void generic500DoesNotRevealInternalExceptionDetails() throws Exception {
        MvcResult result = mockMvc.perform(get("/test-only/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.error.message").value("Unexpected error"))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).doesNotContain("SQL syntax", "SELECT ", "password", "com.codeaddict",
                "IllegalStateException", "java.lang", "at ", "stackTrace");
        assertThat(result.getResponse().getHeaders(ApiErrorResponse.HEADER_NAME)).hasSize(1);
        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .matches("req_[0-9a-f]{32}")
                .isEqualTo(jsonValue(result, "/error/request_id"));
    }

    @Test
    void generic500LogsOnlyRequestIdMethodAndExceptionClass() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ApiExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MvcResult result = mockMvc.perform(get("/test-only/boom"))
                    .andExpect(status().isInternalServerError())
                    .andReturn();

            String requestId = result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME);
            assertThat(appender.list).hasSize(1);
            ILoggingEvent event = appender.list.getFirst();
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getThrowableProxy()).isNull();
            assertThat(event.getFormattedMessage())
                    .contains(requestId, "GET", "java.lang.IllegalStateException")
                    .doesNotContain("SQL syntax", "SELECT ", "password", "SecretService",
                            "/test-only/boom", "at ", "java.lang.IllegalStateException: ");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void malformedJsonReturnsValidationFailedEnvelope() throws Exception {
        MvcResult result = mockMvc.perform(post("/test-only/echo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.message").value("Malformed or invalid request"))
                .andReturn();

        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .isEqualTo(jsonValue(result, "/error/request_id"));
        assertThat(result.getResponse().getContentAsString()).doesNotContain("HttpMessageNotReadableException");
    }

    @Test
    void accountLockedReturnsRetryAfterAndRequestId() throws Exception {
        MvcResult result = mockMvc.perform(get("/test-only/locked"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("ACCOUNT_LOCKED"))
                .andExpect(jsonPath("$.error.retry_after_seconds").value(900))
                .andReturn();

        assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("900");
        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .isEqualTo(jsonValue(result, "/error/request_id"));
    }

    @Test
    void methodNotSupportedReturns405EnvelopeWithAllowHeader() throws Exception {
        MvcResult result = mockMvc.perform(get("/test-only/echo"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error.code").value("METHOD_NOT_ALLOWED"))
                .andReturn();

        assertThat(result.getResponse().getHeader("Allow")).contains("POST");
        assertThat(result.getResponse().getContentAsString()).doesNotContain("HttpRequestMethodNotSupportedException");
        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .isEqualTo(jsonValue(result, "/error/request_id"));
    }

    @Test
    void unsupportedMediaTypeReturns415Envelope() throws Exception {
        MvcResult result = mockMvc.perform(post("/test-only/echo")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_MEDIA_TYPE"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain("HttpMediaTypeNotSupportedException");
        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .isEqualTo(jsonValue(result, "/error/request_id"));
    }

    @Test
    void databaseOutageExceptionsReturn503WithoutSqlOrConnectionDetails() throws Exception {
        for (String path : new String[]{"/test-only/db-resource-down", "/test-only/db-tx-down"}) {
            MvcResult result = mockMvc.perform(get(path))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("SERVICE_UNAVAILABLE"))
                    .andExpect(jsonPath("$.error.message").isNotEmpty())
                    .andReturn();

            String body = result.getResponse().getContentAsString();
            assertThat(body).doesNotContain("jdbc:mysql", "db.internal", "hunter2secret", "password=",
                    "SQLException", "CannotGetJdbcConnectionException", "CannotCreateTransactionException", "at ");
            assertThat(result.getResponse().getHeaders(ApiErrorResponse.HEADER_NAME)).hasSize(1);
            assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                    .isEqualTo(jsonValue(result, "/error/request_id"));
        }
    }

    private static String jsonValue(MvcResult result, String pointer) throws Exception {
        return new ObjectMapper().readTree(result.getResponse().getContentAsString()).at(pointer).asText();
    }

    @Test
    void missingRequestParameterReturnsFieldErrorWithSame400Envelope() throws Exception {
        mockMvc.perform(get("/test-only/params"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.message").value("Malformed or invalid request"))
                .andExpect(jsonPath("$.error.fields.length()").value(1))
                .andExpect(jsonPath("$.error.fields[0].field").value("count"))
                .andExpect(jsonPath("$.error.fields[0].message").value("Invalid or missing parameter value"))
                .andExpect(jsonPath("$.error.request_id").isNotEmpty());
    }

    @Test
    void typeMismatchParameterReturnsFieldErrorWithoutLeakingSubmittedValue() throws Exception {
        MvcResult result = mockMvc.perform(get("/test-only/params?count=secret-input-999"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.message").value("Malformed or invalid request"))
                .andExpect(jsonPath("$.error.fields.length()").value(1))
                .andExpect(jsonPath("$.error.fields[0].field").value("count"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("secret-input-999", "MethodArgumentTypeMismatchException");
    }

    @RestController
    static class TestOnlyController {

        @GetMapping("/test-only/boom")
        void boom() {
            throw new IllegalStateException("SQL syntax error near SELECT password FROM users "
                    + "at com.codeaddict.internal.SecretService");
        }

        @GetMapping("/test-only/locked")
        void locked() {
            throw new AccountLockedException(900);
        }

        @PostMapping("/test-only/echo")
        Map<String, Object> echo(@RequestBody Map<String, Object> body) {
            return body;
        }

        @PostMapping("/test-only/login-dto")
        Map<String, Object> loginDto(@RequestBody LoginRequest body) {
            return Map.of("email", body.getEmail());
        }

        @GetMapping("/test-only/params")
        Map<String, Object> params(@RequestParam("count") Integer count) {
            return Map.of("count", count);
        }

        @GetMapping("/test-only/db-resource-down")
        void dbResourceDown() {
            throw new CannotGetJdbcConnectionException(
                    "Could not get JDBC Connection to jdbc:mysql://db.internal:3306/codeaddict",
                    new SQLException("Access denied password=hunter2secret"));
        }

        @GetMapping("/test-only/db-tx-down")
        void dbTxDown() {
            throw new CannotCreateTransactionException(
                    "Cannot create JDBC transaction to jdbc:mysql://db.internal:3306",
                    new SQLException("Communications link failure password=hunter2secret"));
        }
    }

    @Test
    void unknownJsonFieldIsMappedToValidationFailedWithoutLeakingFieldDetails() throws Exception {
        ObjectMapper strictMapper = new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        MockMvc strictMvc = MockMvcBuilders.standaloneSetup(new TestOnlyController())
                .setControllerAdvice(new ApiExceptionHandler(strictMapper))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(strictMapper))
                .addFilters(new RequestIdFilter())
                .build();

        MvcResult result = strictMvc.perform(post("/test-only/login-dto")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@example.com\",\"password\":\"Passw0rd123\",\"admin\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.message").value("Malformed or invalid request"))
                .andReturn();

        assertThat(result.getResponse().getHeader(ApiErrorResponse.HEADER_NAME))
                .isEqualTo(jsonValue(result, "/error/request_id"));
        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("UnrecognizedPropertyException", "HttpMessageNotReadableException", "admin");
    }
}
