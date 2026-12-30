package com.codeaddict.auth.security;

import com.codeaddict.auth.service.JwtService;
import java.util.Optional;
import com.codeaddict.common.web.ApiErrorResponse;
import com.codeaddict.common.web.RequestIdFilter;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger LOG = LoggerFactory.getLogger(JwtAuthenticationFilter.class);

    private final JwtService jwtService;
    private final JwtCookieService jwtCookieService;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtService jwtService, JwtCookieService jwtCookieService,
                                   UserRepository userRepository, ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.jwtCookieService = jwtCookieService;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Optional<String> cookieToken = jwtCookieService.readCookie(request);
        if (cookieToken.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            Claims claims = jwtService.parseAndValidate(cookieToken.get());
            Long userId = Long.valueOf(claims.getSubject());
            if (SecurityContextHolder.getContext().getAuthentication() == null) {
                User user = userRepository.findById(userId).orElse(null);
                if (user != null && user.getStatus() == UserStatus.ACTIVE) {
                    var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()));
                    var authentication = new UsernamePasswordAuthenticationToken(user, null, authorities);
                    authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                }
            }
        } catch (JwtException | IllegalArgumentException ex) {
            SecurityContextHolder.clearContext();
        } catch (DataAccessException | CannotCreateTransactionException ex) {
            SecurityContextHolder.clearContext();
            LOG.error("Database unavailable during authentication: request_id={}, method={}, exception_class={}",
                    MDC.get(RequestIdFilter.MDC_KEY), request.getMethod(), ex.getClass().getName());
            ApiErrorResponse.write(request, response, objectMapper, HttpStatus.SERVICE_UNAVAILABLE,
                    "SERVICE_UNAVAILABLE",
                    "Service temporarily unavailable. Please try again shortly.", null);
            return;
        }

        filterChain.doFilter(request, response);
    }
}
