package com.codeaddict.auth.service;

import com.codeaddict.auth.config.LockoutProperties;
import com.codeaddict.auth.web.dto.LoginRequest;
import com.codeaddict.auth.web.dto.RegisterRequest;
import com.codeaddict.auth.web.dto.UserResponse;
import com.codeaddict.common.util.AccountKeys;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AuthService {

    private static final String DUMMY_PASSWORD_INPUT = "codeaddict-dummy-argon2-timing-equalizer-7d9f2c61a4";

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final LockoutProperties lockoutProperties;
    private final Clock clock;
    private final TransactionTemplate loginTransaction;
    private final String dummyPasswordHash;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder,
                       JwtService jwtService, LockoutProperties lockoutProperties, Clock clock,
                       PlatformTransactionManager transactionManager) {
        if (lockoutProperties.getMaxAttempts() < 1
                || lockoutProperties.getWindow().isZero() || lockoutProperties.getWindow().isNegative()
                || lockoutProperties.getDuration().isZero() || lockoutProperties.getDuration().isNegative()) {
            throw new IllegalArgumentException("Lockout settings must be positive");
        }
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.lockoutProperties = lockoutProperties;
        this.clock = clock;
        this.loginTransaction = new TransactionTemplate(transactionManager);
        this.dummyPasswordHash = passwordEncoder.encode(DUMMY_PASSWORD_INPUT);
    }

    @Transactional
    public UserResponse register(RegisterRequest request) {
        String email = normalizeEmail(request.getEmail());
        if (userRepository.existsByEmail(email)) {
            throw new DuplicateEmailException("An account with this email already exists");
        }

        LocalDateTime now = LocalDateTime.now(clock);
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

    public AuthResult login(LoginRequest request) {
        String email = normalizeEmail(request.getEmail());
        Optional<User> preRead = userRepository.findByEmail(email);
        if (preRead.isEmpty()) {
            passwordEncoder.matches(request.getPassword(), dummyPasswordHash);
            return AuthResult.failedCredentials();
        }

        User snapshot = preRead.get();
        LocalDateTime nowAtPreRead = LocalDateTime.now(clock);
        boolean skippedHashVerification = snapshot.getStatus() == UserStatus.ACTIVE
                && snapshot.getLockedUntil() != null
                && snapshot.getLockedUntil().isAfter(nowAtPreRead);
        String candidateHash = snapshot.getPasswordHash() != null
                ? snapshot.getPasswordHash() : dummyPasswordHash;

        boolean passwordMatches = false;
        if (!skippedHashVerification) {
            passwordMatches = passwordEncoder.matches(request.getPassword(), candidateHash);
        }

        final boolean matched = passwordMatches;
        return loginTransaction.execute(status -> finishLoginUnderLock(
                email, request.getPassword(), candidateHash, matched, skippedHashVerification));
    }

    private AuthResult finishLoginUnderLock(String email, String rawPassword, String candidateHash,
                                            boolean passwordMatches, boolean skippedHashVerification) {
        Optional<User> lockedUser = userRepository.findByEmailForUpdate(email);
        if (lockedUser.isEmpty()) {
            return AuthResult.failedCredentials();
        }
        User user = lockedUser.get();
        LocalDateTime now = LocalDateTime.now(clock);

        LocalDateTime lockedUntil = user.getLockedUntil();
        if (lockedUntil != null && !lockedUntil.isAfter(now)) {
            user.setLockedUntil(null);
            user.setFailedLoginCount(0);
            user.setFailedLoginWindowStart(null);
            lockedUntil = null;
        }

        if (user.getStatus() != UserStatus.ACTIVE || user.getPasswordHash() == null) {
            String passwordHash = user.getPasswordHash() != null ? user.getPasswordHash() : dummyPasswordHash;
            if (skippedHashVerification || !passwordHash.equals(candidateHash)) {
                passwordEncoder.matches(rawPassword, passwordHash);
            }
            userRepository.saveAndFlush(user);
            return AuthResult.failedCredentials();
        }
        if (lockedUntil != null && lockedUntil.isAfter(now)) {
            return AuthResult.locked(retryAfterSeconds(now, lockedUntil));
        }

        boolean verified = !skippedHashVerification && passwordHashEquals(user.getPasswordHash(), candidateHash)
                ? passwordMatches
                : passwordEncoder.matches(rawPassword, user.getPasswordHash());
        if (!verified) {
            return recordFailedLogin(user);
        }

        user.setFailedLoginCount(0);
        user.setFailedLoginWindowStart(null);
        user.setLockedUntil(null);
        userRepository.saveAndFlush(user);
        String token = jwtService.generateToken(user.getId(), user.getEmail(), user.getRole().name());
        return new AuthResult(UserResponse.from(user), token, jwtService.getExpirationMs());
    }

    private static boolean passwordHashEquals(String left, String right) {
        return left != null && left.equals(right);
    }

    private AuthResult recordFailedLogin(User user) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime windowStart = user.getFailedLoginWindowStart();
        Duration window = lockoutProperties.getWindow();
        int failures;
        if (windowStart == null || !windowStart.plus(window).isAfter(now)) {
            windowStart = now;
            failures = 0;
            user.setFailedLoginWindowStart(windowStart);
        } else {
            failures = user.getFailedLoginCount();
        }
        failures++;
        user.setFailedLoginCount(failures);
        if (failures >= lockoutProperties.getMaxAttempts()) {
            LocalDateTime until = now.plus(lockoutProperties.getDuration());
            user.setLockedUntil(until);
            user.setFailedLoginWindowStart(null);
            userRepository.saveAndFlush(user);
            return AuthResult.locked(retryAfterSeconds(now, until));
        }
        userRepository.saveAndFlush(user);
        return AuthResult.failedCredentials();
    }

    private static long retryAfterSeconds(LocalDateTime now, LocalDateTime until) {
        long millis = Duration.between(now, until).toMillis();
        return Math.max(1L, (millis + 999L) / 1000L);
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
