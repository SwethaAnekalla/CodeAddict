package com.codeaddict.auth.web;

import com.codeaddict.auth.service.AccountLockedException;
import com.codeaddict.auth.service.DuplicateEmailException;
import com.codeaddict.common.web.ApiErrorResponse;
import com.codeaddict.common.web.RequestIdFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    private final ObjectMapper objectMapper;

    public ApiExceptionHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public void handleValidation(MethodArgumentNotValidException ex,
                                 HttpServletRequest request,
                                 HttpServletResponse response) throws IOException {
        Map<String, String> byField = new LinkedHashMap<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            byField.putIfAbsent(fieldError.getField(),
                    fieldError.getDefaultMessage() == null ? "Invalid value" : fieldError.getDefaultMessage());
        }
        List<ApiErrorResponse.Field> fields = byField.entrySet().stream()
                .map(entry -> new ApiErrorResponse.Field(entry.getKey(), entry.getValue()))
                .toList();
        String message = fields.isEmpty() ? "Validation failed" : fields.getFirst().message();
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED", message, fields);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public void handleBadRequest(HttpMessageNotReadableException ex, HttpServletRequest request,
                                 HttpServletResponse response) throws IOException {
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED", "Malformed or invalid request", null);
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    public void handleBadRequestParameter(Exception ex, HttpServletRequest request,
                                          HttpServletResponse response) throws IOException {
        String parameterName = ex instanceof MethodArgumentTypeMismatchException typeMismatch
                ? typeMismatch.getName()
                : ((MissingServletRequestParameterException) ex).getParameterName();
        List<ApiErrorResponse.Field> fields = parameterName == null || parameterName.isBlank()
                ? null
                : List.of(new ApiErrorResponse.Field(parameterName, "Invalid or missing parameter value"));
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED", "Malformed or invalid request", fields);
    }

    @ExceptionHandler(DuplicateEmailException.class)
    public void handleDuplicate(DuplicateEmailException ex, HttpServletRequest request,
                                HttpServletResponse response) throws IOException {
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.CONFLICT,
                "DUPLICATE_EMAIL", "An account with this email already exists", null);
    }

    @ExceptionHandler(BadCredentialsException.class)
    public void handleBadCredentials(BadCredentialsException ex, HttpServletRequest request,
                                     HttpServletResponse response) throws IOException {
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.UNAUTHORIZED,
                "INVALID_CREDENTIALS", "Invalid email or password", null);
    }

    @ExceptionHandler(AccountLockedException.class)
    public void handleAccountLocked(AccountLockedException ex, HttpServletRequest request,
                                    HttpServletResponse response) throws IOException {
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.TOO_MANY_REQUESTS,
                "ACCOUNT_LOCKED", "Account temporarily locked due to too many failed login attempts",
                null, ex.getRetryAfterSeconds());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public void handleNotFound(NoResourceFoundException ex, HttpServletRequest request,
                               HttpServletResponse response) throws IOException {
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.NOT_FOUND,
                "NOT_FOUND", "Resource not found", null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public void handleMethodNotSupported(HttpRequestMethodNotSupportedException ex,
                                         HttpServletRequest request,
                                         HttpServletResponse response) throws IOException {
        copyHeaders(ex.getHeaders(), response);
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.METHOD_NOT_ALLOWED,
                "METHOD_NOT_ALLOWED", "Request method is not supported", null);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public void handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex,
                                          HttpServletRequest request,
                                          HttpServletResponse response) throws IOException {
        copyHeaders(ex.getHeaders(), response);
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "UNSUPPORTED_MEDIA_TYPE", "Media type is not supported", null);
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    public void handleDatabaseUnavailable(Exception ex, HttpServletRequest request,
                                          HttpServletResponse response) throws IOException {
        LOG.error("Database unavailable: request_id={}, method={}, exception_class={}",
                MDC.get(RequestIdFilter.MDC_KEY), request.getMethod(), ex.getClass().getName());
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.SERVICE_UNAVAILABLE,
                "SERVICE_UNAVAILABLE",
                "Service temporarily unavailable. Please try again shortly.", null);
    }

    private static void copyHeaders(HttpHeaders headers, HttpServletResponse response) {
        if (headers != null) {
            headers.forEach((name, values) -> response.setHeader(name, String.join(", ", values)));
        }
    }

    @ExceptionHandler(Exception.class)
    public void handleGeneric(Exception ex, HttpServletRequest request,
                              HttpServletResponse response) throws IOException {
        if (ex instanceof AccessDeniedException || ex instanceof AuthenticationException) {
            throw (RuntimeException) ex;
        }
        LOG.error("Unhandled exception: request_id={}, method={}, exception_class={}",
                MDC.get(RequestIdFilter.MDC_KEY), request.getMethod(), ex.getClass().getName());
        ApiErrorResponse.write(request, response, objectMapper, HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR", "Unexpected error", null);
    }
}
