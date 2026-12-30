package com.codeaddict.common.config;

import com.codeaddict.auth.config.CookieProperties;
import com.codeaddict.auth.config.CorsProperties;
import com.codeaddict.auth.security.ClientIpResolver;
import com.codeaddict.auth.security.JwtAuthenticationFilter;
import com.codeaddict.auth.security.JwtCookieService;
import com.codeaddict.auth.security.RateLimitFilter;
import com.codeaddict.auth.service.IpRateLimiter;
import com.codeaddict.auth.service.JwtService;
import com.codeaddict.auth.web.AuthController;
import com.codeaddict.common.web.ApiErrorResponse;
import com.codeaddict.user.persistence.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Stateless cookie-based JWT auth: SameSite cookies plus a required CSRF header;
 * public registration/login/csrf/health, everything else authenticated.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    CorsConfigurationSource corsConfigurationSource(CorsProperties corsProperties) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(corsProperties.getAllowedOrigins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-XSRF-TOKEN", "X-CSRF-TOKEN"));
        configuration.setExposedHeaders(List.of(ApiErrorResponse.HEADER_NAME, "Retry-After"));
        configuration.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    CsrfTokenRepository csrfTokenRepository(CookieProperties cookieProperties) {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setSecure(cookieProperties.isSecure() ? Boolean.TRUE : null);
        repository.setCookieCustomizer(cookie ->
                cookie.path("/").sameSite(cookieProperties.getSameSite()));
        return repository;
    }

    @Bean
    JwtAuthenticationFilter jwtAuthenticationFilter(JwtService jwtService,
                                                     JwtCookieService jwtCookieService,
                                                     UserRepository userRepository,
                                                     ObjectMapper objectMapper) {
        return new JwtAuthenticationFilter(jwtService, jwtCookieService, userRepository, objectMapper);
    }

    @Bean
    FilterRegistrationBean<JwtAuthenticationFilter> jwtAuthenticationFilterRegistration(
            JwtAuthenticationFilter jwtAuthenticationFilter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration =
                new FilterRegistrationBean<>(jwtAuthenticationFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    RateLimitFilter rateLimitFilter(IpRateLimiter rateLimiter,
                                    ClientIpResolver clientIpResolver,
                                    ObjectMapper objectMapper) {
        return new RateLimitFilter(rateLimiter, clientIpResolver, objectMapper);
    }

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(RateLimitFilter rateLimitFilter) {
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(rateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http,
                                            JwtAuthenticationFilter jwtAuthenticationFilter,
                                            RateLimitFilter rateLimitFilter,
                                            JwtCookieService jwtCookieService,
                                            CorsConfigurationSource corsConfigurationSource,
                                            CsrfTokenRepository csrfTokenRepository,
                                            ObjectMapper objectMapper) throws Exception {
        http
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokenRepository))
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout
                        .logoutUrl(AuthController.BASE_PATH + "/logout")
                        .logoutSuccessHandler((request, response, authentication) -> {
                            jwtCookieService.clearCookie(request, response);
                            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                        }))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/actuator/health",
                                AuthController.BASE_PATH + "/csrf",
                                AuthController.BASE_PATH + "/register",
                                AuthController.BASE_PATH + "/login",
                                AuthController.BASE_PATH + "/logout").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                ApiErrorResponse.write(request, response, objectMapper,
                                        HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED",
                                        "Authentication required", null))
                        .accessDeniedHandler((request, response, accessDeniedException) -> {
                            boolean csrf = accessDeniedException instanceof CsrfException;
                            ApiErrorResponse.write(request, response, objectMapper,
                                    HttpStatus.FORBIDDEN,
                                    csrf ? "CSRF_FAILED" : "ACCESS_DENIED",
                                    csrf ? "CSRF token missing or invalid" : "Access denied", null);
                        }))
                .addFilterBefore(rateLimitFilter, CsrfFilter.class)
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
