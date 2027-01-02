package com.codeaddict.common.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

public final class ApiErrorResponse {

    public static final String HEADER_NAME = "X-Request-ID";
    public static final String REQUEST_ATTRIBUTE = ApiErrorResponse.class.getName() + ".REQUEST_ID";

    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("req_[0-9a-f]{32}");

    private ApiErrorResponse() {
    }

    public record Field(String field, String message) {
    }

    public static String newRequestId() {
        return "req_" + UUID.randomUUID().toString().replace("-", "");
    }

    public static String resolveRequestId(HttpServletRequest request, HttpServletResponse response) {
        Object attribute = request.getAttribute(REQUEST_ATTRIBUTE);
        String requestId = attribute instanceof String candidate && REQUEST_ID_PATTERN.matcher(candidate).matches()
                ? candidate
                : newRequestId();
        response.setHeader(HEADER_NAME, requestId);
        return requestId;
    }

    public static void write(HttpServletRequest request,
                             HttpServletResponse response,
                             ObjectMapper objectMapper,
                             HttpStatus status,
                             String code,
                              String message,
                              List<Field> fields) throws IOException {
        write(request, response, objectMapper, status, code, message, fields, null);
    }

    public static void write(HttpServletRequest request,
                             HttpServletResponse response,
                             ObjectMapper objectMapper,
                             HttpStatus status,
                             String code,
                             String message,
                             List<Field> fields,
                             Long retryAfterSeconds) throws IOException {
        String requestId = resolveRequestId(request, response);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("request_id", requestId);
        if (fields != null && !fields.isEmpty()) {
            error.put("fields", fields.stream()
                    .map(field -> Map.of("field", field.field(), "message", field.message()))
                    .toList());
        }
        if (retryAfterSeconds != null) {
            error.put("retry_after_seconds", retryAfterSeconds);
            response.setHeader("Retry-After", Long.toString(retryAfterSeconds));
        }
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getOutputStream(), Map.of("error", error));
    }
}
