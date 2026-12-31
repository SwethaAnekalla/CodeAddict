package com.codeaddict.auth.web;

import com.codeaddict.auth.security.JwtCookieService;
import com.codeaddict.auth.service.AccountLockedException;
import com.codeaddict.auth.service.AuthResult;
import com.codeaddict.auth.service.AuthService;
import com.codeaddict.auth.web.dto.LoginRequest;
import com.codeaddict.auth.web.dto.RegisterRequest;
import com.codeaddict.auth.web.dto.UserResponse;
import com.codeaddict.user.domain.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(AuthController.BASE_PATH)
public class AuthController {

    public static final String BASE_PATH = "/api/v1/auth";

    private final AuthService authService;
    private final JwtCookieService jwtCookieService;

    public AuthController(AuthService authService, JwtCookieService jwtCookieService) {
        this.authService = authService;
        this.jwtCookieService = jwtCookieService;
    }

    @PostMapping("/register")
    public ResponseEntity<UserResponse> register(@Valid @RequestBody RegisterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(authService.register(request));
    }

    @PostMapping("/login")
    public ResponseEntity<UserResponse> login(@Valid @RequestBody LoginRequest request,
                                              HttpServletRequest servletRequest,
                                              HttpServletResponse servletResponse) {
        AuthResult result = authService.login(request);
        if (result.retryAfterSeconds() != null) {
            throw new AccountLockedException(result.retryAfterSeconds());
        }
        if (result.user() == null) {
            throw new BadCredentialsException("Invalid email or password");
        }
        jwtCookieService.setCookie(servletRequest, servletResponse, result.token());
        return ResponseEntity.ok(result.user());
    }

    @GetMapping("/me")
    public ResponseEntity<UserResponse> me(Authentication authentication) {
        User user = (User) authentication.getPrincipal();
        return ResponseEntity.ok(authService.getCurrentUser(user.getId()));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest servletRequest,
                                       HttpServletResponse servletResponse) {
        jwtCookieService.clearCookie(servletRequest, servletResponse);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/csrf")
    public ResponseEntity<Map<String, String>> csrf(CsrfToken csrfToken) {
        return ResponseEntity.ok(Map.of("csrfToken", csrfToken.getToken()));
    }
}
