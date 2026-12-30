package com.codeaddict.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codeaddict.auth.config.LockoutProperties;
import com.codeaddict.auth.web.dto.LoginRequest;
import com.codeaddict.auth.web.dto.RegisterRequest;
import com.codeaddict.auth.web.dto.UserResponse;
import com.codeaddict.common.util.MutableClock;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class AuthServiceTest {

    private static final String DUMMY_HASH =
            "$argon2id$v=19$m=65536,t=3,p=1$ZHVtbXlzYWx0MTIzNDU2$ZHVtbXloYXNoMTIzNDU2Nzg5MA";
    private static final String USER_HASH =
            "$argon2id$v=19$m=65536,t=3,p=1$dXNlcnNhbHQxMjM0NTY$cmVhbHVzZXJoYXNoMTIzNDU2Nzg5";
    private static final String EMAIL = "student@example.com";

    private UserRepository userRepository;
    private PasswordEncoder passwordEncoder;
    private JwtService jwtService;
    private LockoutProperties lockoutProperties;
    private MutableClock clock;
    private PlatformTransactionManager transactionManager;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        passwordEncoder = mock(PasswordEncoder.class);
        jwtService = mock(JwtService.class);
        lockoutProperties = new LockoutProperties();
        clock = new MutableClock(Instant.parse("2026-01-01T12:00:00Z"));
        transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(passwordEncoder.encode(anyString())).thenReturn(DUMMY_HASH);
        authService = new AuthService(userRepository, passwordEncoder, jwtService, lockoutProperties, clock,
                transactionManager);
    }

    @Test
    void unknownEmailVerifiesAgainstDummyHashWithoutPersistingOrLocking() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.empty());
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.empty());
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);

        for (int attempt = 1; attempt <= 8; attempt++) {
            AuthResult result = authService.login(loginRequest("WrongPass123"));
            assertThat(result.user()).isNull();
            assertThat(result.retryAfterSeconds()).isNull();
        }

        ArgumentCaptor<String> hashCaptor = ArgumentCaptor.forClass(String.class);
        verify(passwordEncoder, times(8)).matches(eq("WrongPass123"), hashCaptor.capture());
        assertThat(hashCaptor.getAllValues()).containsOnly(DUMMY_HASH);
        assertThat(DUMMY_HASH).isNotEqualTo(USER_HASH);
        verify(passwordEncoder, times(1)).encode(anyString());
        verify(userRepository, never()).save(any());
        verify(userRepository, never()).saveAndFlush(any());
        verifyNoInteractions(jwtService);
    }

    @Test
    void unknownEmailUsesRealArgon2VerificationAgainstStartupDummyHash() {
        PasswordEncoder realEncoder = new Argon2PasswordEncoder(16, 32, 1, 65536, 3);
        AuthService realService = new AuthService(userRepository, realEncoder, jwtService,
                new LockoutProperties(), clock, transactionManager);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.empty());
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.empty());

        AuthResult result = realService.login(loginRequest("NotTheRightPassword1"));

        assertThat(result.user()).isNull();
        assertThat(result.retryAfterSeconds()).isNull();
        verify(userRepository, never()).save(any());
        verify(userRepository, never()).saveAndFlush(any());
    }

    @Test
    void wrongPasswordOnExistingAccountUsesUserHashAndLocksOnFifthAttempt() {
        User user = activeUser();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(passwordEncoder.matches("WrongPass123", USER_HASH)).thenReturn(false);

        for (int attempt = 1; attempt <= 4; attempt++) {
            AuthResult result = authService.login(loginRequest("WrongPass123"));
            assertThat(result.user()).isNull();
            assertThat(result.retryAfterSeconds()).isNull();
            assertThat(user.getFailedLoginCount()).isEqualTo(attempt);
            assertThat(user.getLockedUntil()).isNull();
            if (attempt == 1) {
                assertThat(user.getFailedLoginWindowStart())
                        .isEqualTo(LocalDateTime.now(clock));
            } else {
                assertThat(user.getFailedLoginWindowStart())
                        .isEqualTo(LocalDateTime.of(2026, 1, 1, 12, 0));
            }
            clock.advance(Duration.ofMinutes(2));
        }

        AuthResult fifth = authService.login(loginRequest("WrongPass123"));
        assertThat(fifth.user()).isNull();
        assertThat(fifth.retryAfterSeconds()).isEqualTo(900L);
        assertThat(user.getFailedLoginCount()).isEqualTo(5);
        assertThat(user.getFailedLoginWindowStart()).isNull();
        assertThat(user.getLockedUntil()).isEqualTo(LocalDateTime.now(clock).plusMinutes(15));

        when(passwordEncoder.matches("Passw0rd123", USER_HASH)).thenReturn(true);
        AuthResult lockedCorrectPassword = authService.login(loginRequest("Passw0rd123"));
        assertThat(lockedCorrectPassword.retryAfterSeconds()).isEqualTo(900L);
        verify(passwordEncoder, never()).matches(eq("Passw0rd123"), anyString());
    }

    @Test
    void windowBoundaryIsTenMinutesFromFirstFailureNotRolling() {
        User user = activeUser();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);

        authService.login(loginRequest("WrongPass123"));
        for (int attempt = 2; attempt <= 4; attempt++) {
            authService.login(loginRequest("WrongPass123"));
        }
        assertThat(user.getFailedLoginCount()).isEqualTo(4);

        clock.advance(Duration.ofMinutes(9).plusSeconds(59));
        AuthResult insideWindow = authService.login(loginRequest("WrongPass123"));
        assertThat(insideWindow.retryAfterSeconds()).isEqualTo(900L);

        User secondUser = activeUser();
        secondUser.setLockedUntil(null);
        secondUser.setFailedLoginCount(0);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(secondUser));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(secondUser));
        clock.reset(Instant.parse("2026-01-01T12:00:00Z"));
        for (int attempt = 1; attempt <= 4; attempt++) {
            authService.login(loginRequest("WrongPass123"));
        }
        clock.advance(Duration.ofMinutes(10));
        AuthResult atBoundary = authService.login(loginRequest("WrongPass123"));
        assertThat(atBoundary.retryAfterSeconds()).isNull();
        assertThat(secondUser.getFailedLoginCount()).isEqualTo(1);
        assertThat(secondUser.getFailedLoginWindowStart()).isEqualTo(LocalDateTime.now(clock));
        assertThat(secondUser.getLockedUntil()).isNull();
    }

    @Test
    void lockTimestampsUseClockSampledAfterRowLockAndPasswordVerification() {
        User user = activeUser();
        user.setFailedLoginCount(4);
        user.setFailedLoginWindowStart(LocalDateTime.of(2026, 1, 1, 11, 55));
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenAnswer(inv -> {
            clock.advance(Duration.ofSeconds(30));
            return Optional.of(user);
        });
        when(passwordEncoder.matches("WrongPass123", USER_HASH)).thenAnswer(inv -> {
            clock.advance(Duration.ofSeconds(10));
            return false;
        });
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthResult locked = authService.login(loginRequest("WrongPass123"));

        assertThat(locked.retryAfterSeconds()).isEqualTo(900L);
        assertThat(user.getLockedUntil()).isEqualTo(LocalDateTime.of(2026, 1, 1, 12, 15, 40));
        assertThat(user.getFailedLoginCount()).isEqualTo(5);
    }

    @Test
    void lockedAccountRetryAfterUsesClockSampledAfterRowLockWait() {
        User user = activeUser();
        user.setLockedUntil(LocalDateTime.of(2026, 1, 1, 12, 10));
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenAnswer(inv -> {
            clock.advance(Duration.ofMinutes(1));
            return Optional.of(user);
        });

        AuthResult locked = authService.login(loginRequest("Passw0rd123"));

        assertThat(locked.retryAfterSeconds()).isEqualTo(540L);
        assertThat(user.getLockedUntil()).isEqualTo(LocalDateTime.of(2026, 1, 1, 12, 10));
        verify(passwordEncoder, never()).matches(eq("Passw0rd123"), anyString());
        verify(userRepository, never()).saveAndFlush(any());
    }

    @Test
    void lockExpiresAfterFifteenMinutesViaClockWithoutSleeping() {
        User user = activeUser();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);

        for (int attempt = 1; attempt <= 5; attempt++) {
            authService.login(loginRequest("WrongPass123"));
        }
        assertThat(user.getLockedUntil()).isNotNull();

        clock.advance(Duration.ofMinutes(14).plusSeconds(59));
        when(passwordEncoder.matches("Passw0rd123", USER_HASH)).thenReturn(true);
        AuthResult stillLocked = authService.login(loginRequest("Passw0rd123"));
        assertThat(stillLocked.user()).isNull();
        assertThat(stillLocked.retryAfterSeconds()).isEqualTo(1L);

        clock.advance(Duration.ofSeconds(1));
        when(jwtService.generateToken(user.getId(), user.getEmail(), "STUDENT")).thenReturn("signed.jwt.token");
        when(jwtService.getExpirationMs()).thenReturn(3600000L);
        AuthResult unlocked = authService.login(loginRequest("Passw0rd123"));
        assertThat(unlocked.user()).isInstanceOf(UserResponse.class);
        assertThat(unlocked.token()).isEqualTo("signed.jwt.token");
        assertThat(user.getLockedUntil()).isNull();
        assertThat(user.getFailedLoginCount()).isZero();
        assertThat(user.getFailedLoginWindowStart()).isNull();
    }

    @Test
    void wrongPasswordAfterLockExpiryStartsFreshFailureWindow() {
        User user = activeUser();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);

        for (int attempt = 1; attempt <= 5; attempt++) {
            authService.login(loginRequest("WrongPass123"));
        }
        clock.advance(Duration.ofMinutes(15));

        AuthResult afterExpiry = authService.login(loginRequest("WrongPass123"));
        assertThat(afterExpiry.user()).isNull();
        assertThat(afterExpiry.retryAfterSeconds()).isNull();
        assertThat(user.getLockedUntil()).isNull();
        assertThat(user.getFailedLoginCount()).isEqualTo(1);
        assertThat(user.getFailedLoginWindowStart()).isEqualTo(LocalDateTime.now(clock));
    }

    @Test
    void successfulLoginClearsFailureTracking() {
        User user = activeUser();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(passwordEncoder.matches("WrongPass123", USER_HASH)).thenReturn(false);
        when(passwordEncoder.matches("Passw0rd123", USER_HASH)).thenReturn(true);
        when(jwtService.generateToken(user.getId(), user.getEmail(), "STUDENT")).thenReturn("jwt.value");
        when(jwtService.getExpirationMs()).thenReturn(3600000L);

        authService.login(loginRequest("WrongPass123"));
        authService.login(loginRequest("WrongPass123"));
        assertThat(user.getFailedLoginCount()).isEqualTo(2);

        AuthResult success = authService.login(loginRequest("Passw0rd123"));
        assertThat(success.user()).isNotNull();
        assertThat(user.getFailedLoginCount()).isZero();
        assertThat(user.getFailedLoginWindowStart()).isNull();
        assertThat(user.getLockedUntil()).isNull();
    }

    @Test
    void deactivatedAccountVerifiesPasswordButNeverLocksOrIssuesToken() {
        User user = activeUser();
        user.setStatus(UserStatus.DEACTIVATED);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);

        for (int attempt = 1; attempt <= 6; attempt++) {
            AuthResult result = authService.login(loginRequest("WrongPass123"));
            assertThat(result.user()).isNull();
            assertThat(result.retryAfterSeconds()).isNull();
        }
        assertThat(user.getFailedLoginCount()).isZero();
        assertThat(user.getLockedUntil()).isNull();
        verify(passwordEncoder, times(6)).matches("WrongPass123", USER_HASH);
        verifyNoInteractions(jwtService);
    }

    @Test
    void deactivatedLockedAccountReturnsGenericCredentialsWithoutLockLeak() {
        User user = activeUser();
        user.setStatus(UserStatus.DEACTIVATED);
        user.setLockedUntil(LocalDateTime.of(2026, 1, 1, 12, 15));
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);

        AuthResult result = authService.login(loginRequest("Passw0rd123"));

        assertThat(result.user()).isNull();
        assertThat(result.retryAfterSeconds()).isNull();
        assertThat(user.getLockedUntil()).isEqualTo(LocalDateTime.of(2026, 1, 1, 12, 15));
        assertThat(user.getFailedLoginCount()).isZero();
        verify(passwordEncoder).matches("Passw0rd123", USER_HASH);
        verifyNoInteractions(jwtService);
    }

    @Test
    void registerHashesPasswordOnceAndDoesNotExposeIt() {
        RegisterRequest request = new RegisterRequest();
        request.setName("Ada");
        request.setEmail("  Ada@Example.COM ");
        request.setPassword("Passw0rd123");
        request.setPrivacyNoticeAccepted(true);
        when(userRepository.existsByEmail("ada@example.com")).thenReturn(false);
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> {
            User saved = inv.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 42L);
            return saved;
        });

        UserResponse response = authService.register(request);
        assertThat(response.getEmail()).isEqualTo("ada@example.com");
        assertThat(response.getId()).isEqualTo(42L);

        ArgumentCaptor<User> userCaptor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).saveAndFlush(userCaptor.capture());
        User saved = userCaptor.getValue();
        assertThat(saved.getPasswordHash()).isEqualTo(DUMMY_HASH);
        assertThat(saved.getPasswordHash()).isNotEqualTo("Passw0rd123");
        assertThat(saved.getRole()).isEqualTo(UserRole.STUDENT);
        assertThat(saved.getCreatedAt()).isEqualTo(LocalDateTime.now(clock));
    }

    @Test
    void passwordVerificationRunsOutsideTransactionAndBeforeRowLock() {
        PlatformTransactionManager realLifecycleTxManager = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
            }
        };
        User user = activeUser();
        List<Boolean> txActiveDuringMatches = new ArrayList<>();
        List<Boolean> txActiveDuringRowLock = new ArrayList<>();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenAnswer(inv -> {
            txActiveDuringRowLock.add(TransactionSynchronizationManager.isActualTransactionActive());
            return Optional.of(user);
        });
        when(passwordEncoder.matches(anyString(), anyString())).thenAnswer(inv -> {
            txActiveDuringMatches.add(TransactionSynchronizationManager.isActualTransactionActive());
            return false;
        });
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthService trackedService = new AuthService(userRepository, passwordEncoder, jwtService,
                new LockoutProperties(), clock, realLifecycleTxManager);

        AuthResult wrongPassword = trackedService.login(loginRequest("WrongPass123"));
        assertThat(wrongPassword.user()).isNull();
        assertThat(txActiveDuringMatches).containsExactly(false);
        assertThat(txActiveDuringRowLock).containsExactly(true);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();

        InOrder order = inOrder(userRepository, passwordEncoder);
        order.verify(userRepository).findByEmail(EMAIL);
        order.verify(passwordEncoder).matches("WrongPass123", USER_HASH);
        order.verify(userRepository).findByEmailForUpdate(EMAIL);

        txActiveDuringMatches.clear();
        txActiveDuringRowLock.clear();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.empty());
        AuthResult unknownEmail = trackedService.login(loginRequest("WrongPass123"));
        assertThat(unknownEmail.retryAfterSeconds()).isNull();
        assertThat(txActiveDuringMatches).containsExactly(false);
        assertThat(txActiveDuringRowLock).isEmpty();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    }

    @Test
    void lockAcquiredConcurrentlyDuringPasswordHashIsRespectedWithoutExtendingLock() {
        User user = activeUser();
        LocalDateTime concurrentLockUntil = LocalDateTime.of(2026, 1, 1, 12, 15);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.findByEmailForUpdate(EMAIL)).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("WrongPass123", USER_HASH)).thenAnswer(inv -> {
            user.setLockedUntil(concurrentLockUntil);
            return false;
        });

        AuthResult result = authService.login(loginRequest("WrongPass123"));

        assertThat(result.user()).isNull();
        assertThat(result.retryAfterSeconds()).isEqualTo(900L);
        assertThat(user.getLockedUntil()).isEqualTo(concurrentLockUntil);
        assertThat(user.getFailedLoginCount()).isZero();
        verify(userRepository, never()).saveAndFlush(any());
    }

    private static LoginRequest loginRequest(String password) {
        LoginRequest request = new LoginRequest();
        request.setEmail(EMAIL);
        request.setPassword(password);
        return request;
    }

    private static User activeUser() {
        User user = new User();
        ReflectionTestUtils.setField(user, "id", 7L);
        user.setEmail(EMAIL);
        user.setDisplayName("Student");
        user.setPasswordHash(USER_HASH);
        user.setRole(UserRole.STUDENT);
        user.setStatus(UserStatus.ACTIVE);
        user.setFailedLoginCount(0);
        return user;
    }

}
