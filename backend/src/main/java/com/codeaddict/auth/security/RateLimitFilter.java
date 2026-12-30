package com.codeaddict.auth.security;

import com.codeaddict.auth.service.IpRateLimiter;
import com.codeaddict.auth.web.AuthController;
import com.codeaddict.common.web.ApiErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

public class RateLimitFilter extends OncePerRequestFilter {

    private static final RequestMatcher LOGIN_MATCHER =
            PathPatternRequestMatcher.withDefaults()
                    .matcher(HttpMethod.POST, AuthController.BASE_PATH + "/login");
    private static final RequestMatcher REGISTER_MATCHER =
            PathPatternRequestMatcher.withDefaults()
                    .matcher(HttpMethod.POST, AuthController.BASE_PATH + "/register");

    private final IpRateLimiter rateLimiter;
    private final ClientIpResolver clientIpResolver;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(IpRateLimiter rateLimiter, ClientIpResolver clientIpResolver,
                           ObjectMapper objectMapper) {
        this.rateLimiter = rateLimiter;
        this.clientIpResolver = clientIpResolver;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        boolean login = LOGIN_MATCHER.matches(request);
        boolean register = !login && REGISTER_MATCHER.matches(request);
        if (!login && !register) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientIp = clientIpResolver.resolve(request);
        IpRateLimiter.RateLimitDecision decision = login
                ? rateLimiter.checkLogin(clientIp)
                : rateLimiter.checkRegistration(clientIp);
        if (!decision.allowed()) {
            ApiErrorResponse.write(request, response, objectMapper, HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMITED", "Too many requests. Please try again later.",
                    null, decision.retryAfterSeconds());
            return;
        }

        filterChain.doFilter(request, response);
    }
}
