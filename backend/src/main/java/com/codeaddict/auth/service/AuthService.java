package com.codeaddict.auth.service;

import com.codeaddict.auth.web.dto.LoginRequest;
import com.codeaddict.auth.web.dto.RegisterRequest;
import com.codeaddict.auth.web.dto.UserResponse;
import com.codeaddict.common.util.AccountKeys;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final int FAILURE_WINDOW_MINUTES = 10;
    private static final int LOCK_DURATION_MINUTES = 15;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public UserResponse register(RegisterRequest request) {
        String email = normalizeEmail(request.getEmail());
        if (userRepository.existsByEmail(email)) {
            throw new DuplicateEmailException("An account with this email already exists");
        }

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        User user = new User();
        user.setAccountKey(AccountKeys.newAccountKey());
        user.setEmail(email);
        user.setDisplayName(request.getName().trim());
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setRole(UserRole.STUDENT);
        user.setStatus(UserStatus.ACTIVE);
        user.setLeaderboardOptIn(false);
        user.setMustChangePassword(false);
        user.setFailedLoginCount(0);
        user.setFailedLoginWindowStart(null);
        user.setLockedUntil(null);
        user.setPrivacyAckAt(now);
        user.setCreatedAt(now);
        user.setUpdatedAt(now);

        try {
            return UserResponse.from(userRepository.saveAndFlush(user));
        } catch (DataIntegrityViolationException ex) {
            throw new DuplicateEmailException("An account with this email already exists");
        }
    }

    @Transactional
    public AuthResult login(LoginRequest request) {
        String email = normalizeEmail(request.getEmail());
        User user = userRepository.findByEmailForUpdate(email)
                .orElseThrow(() -> new BadCredentialsException("Invalid email or password"));

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime lockedUntil = user.getLockedUntil();
        if (lockedUntil != null && lockedUntil.isAfter(now)) {
            return AuthResult.locked(retryAfterSeconds(now, lockedUntil));
        }
        if (lockedUntil != null) {
            user.setLockedUntil(null);
            user.setFailedLoginCount(0);
            user.setFailedLoginWindowStart(null);
        }

        if (user.getStatus() != UserStatus.ACTIVE || user.getPasswordHash() == null) {
            userRepository.saveAndFlush(user);
            return AuthResult.failedCredentials();
        }
        if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
            return recordFailedLogin(user, now);
        }

        user.setFailedLoginCount(0);
        user.setFailedLoginWindowStart(null);
        user.setLockedUntil(null);
        userRepository.saveAndFlush(user);
        String token = jwtService.generateToken(user.getId(), user.getEmail(), user.getRole().name());
        return new AuthResult(UserResponse.from(user), token, jwtService.getExpirationMs());
    }

    private AuthResult recordFailedLogin(User user, LocalDateTime now) {
        LocalDateTime windowStart = user.getFailedLoginWindowStart();
        int failures;
        if (windowStart == null || !windowStart.isAfter(now.minusMinutes(FAILURE_WINDOW_MINUTES))) {
            windowStart = now;
            failures = 0;
            user.setFailedLoginWindowStart(windowStart);
        } else {
            failures = user.getFailedLoginCount();
        }
        failures++;
        user.setFailedLoginCount(failures);
        if (failures >= MAX_FAILED_ATTEMPTS) {
            LocalDateTime until = now.plusMinutes(LOCK_DURATION_MINUTES);
            user.setLockedUntil(until);
            user.setFailedLoginWindowStart(null);
            userRepository.saveAndFlush(user);
            return AuthResult.locked(retryAfterSeconds(now, until));
        }
        userRepository.saveAndFlush(user);
        return AuthResult.failedCredentials();
    }

    private static long retryAfterSeconds(LocalDateTime now, LocalDateTime until) {
        return Math.max(1, Duration.between(now, until).toSeconds());
    }

    @Transactional(readOnly = true)
    public UserResponse getCurrentUser(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new BadCredentialsException("Invalid authentication"));
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new BadCredentialsException("Invalid authentication");
        }
        return UserResponse.from(user);
    }

    private String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }
}
