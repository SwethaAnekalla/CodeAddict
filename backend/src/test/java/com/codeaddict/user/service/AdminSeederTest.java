package com.codeaddict.user.service;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.codeaddict.common.util.AccountKeys;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs the real application (Flyway V1/V2 + ddl-auto=validate + seeder)
 * against a throwaway mysql:8.0 container. The Docker MySQL on localhost:3307
 * is never touched.
 */
@SpringBootTest(properties = {
        "admin.email=",
        "admin.password=",
        "admin.name=",
        "jwt.secret=test-secret-key-at-least-32-chars-long",
        "jwt.expiration-ms=3600000"
})
@Testcontainers
class AdminSeederTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.0");

    @Autowired
    private AdminSeeder seeder;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void cleanUsersTable() {
        // Every test starts from an empty users table (Testcontainers DB only).
        userRepository.deleteAll();
    }

    private long adminCount() {
        return userRepository.countByRole(UserRole.ADMIN);
    }

    private User persistAdmin(String email) {
        return transactionTemplate.execute(status -> {
            User admin = new User();
            admin.setAccountKey(AccountKeys.newAccountKey());
            admin.setEmail(email);
            admin.setDisplayName("Existing admin");
            admin.setRole(UserRole.ADMIN);
            admin.setStatus(UserStatus.ACTIVE);
            admin.setLeaderboardOptIn(false);
            admin.setMustChangePassword(false);
            admin.setFailedLoginCount(0);
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            admin.setCreatedAt(now);
            admin.setUpdatedAt(now);
            return userRepository.save(admin);
        });
    }

    @Test
    void contextBootsAndSchemaValidates() {
        // Reaching this point means Flyway V1/V2 ran and Hibernate validated the
        // entity against the migrated users table (ddl-auto=validate).
        assertThat(userRepository.count()).isZero();
    }

    @Test
    void skipsWhenAdminVariablesAreMissing() {
        AdminSeedOutcome outcome = seeder.seed("", "", "");

        assertThat(outcome).isEqualTo(AdminSeedOutcome.SKIPPED_MISSING_INPUT);
        assertThat(adminCount()).isZero();
    }

    @Test
    void seedsAdminWithLowercasedEmailAndHashedPassword() {
        String email = uniqueEmail("seed.case.admin");
        String rawPassword = "Passw0rd123";

        AdminSeedOutcome outcome = seeder.seed(email.toUpperCase(Locale.ROOT), rawPassword, "Ada Admin");

        assertThat(outcome).isEqualTo(AdminSeedOutcome.SEEDED);
        User saved = userRepository.findByEmail(email).orElseThrow();
        assertThat(saved.getEmail()).isEqualTo(email);
        assertThat(saved.getRole()).isEqualTo(UserRole.ADMIN);
        assertThat(saved.getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(saved.getAccountKey()).hasSize(32).matches("[0-9a-f]{32}");
        assertThat(saved.getPasswordHash()).isNotEqualTo(rawPassword);
        assertThat(passwordEncoder.matches(rawPassword, saved.getPasswordHash())).isTrue();
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getUpdatedAt()).isNotNull();
    }

    @Test
    void secondRunForSameEmailDoesNotDuplicate() {
        String email = uniqueEmail("dup.admin");
        assertThat(seeder.seed(email, "Passw0rd123", "Dup")).isEqualTo(AdminSeedOutcome.SEEDED);
        assertThat(adminCount()).isEqualTo(1);

        AdminSeedOutcome outcome = seeder.seed(email, "Passw0rd456", "Dup");

        assertThat(outcome).isEqualTo(AdminSeedOutcome.SKIPPED_DUPLICATE);
        assertThat(adminCount()).isEqualTo(1);
    }

    @Test
    void rejectsPasswordWithoutDigitOrTooShort() {
        assertThat(seeder.seed(uniqueEmail("short.admin"), "Ab1x", "X"))
                .isEqualTo(AdminSeedOutcome.SKIPPED_INVALID_PASSWORD);
        assertThat(seeder.seed(uniqueEmail("nodigit.admin"), "nodigitshere", "X"))
                .isEqualTo(AdminSeedOutcome.SKIPPED_INVALID_PASSWORD);

        assertThat(adminCount()).isZero();
    }

    @Test
    void neverSeedsBeyondTwoAdmins() {
        // Bring the table to exactly two admins, then try to seed a third.
        persistAdmin(uniqueEmail("cap.one"));
        persistAdmin(uniqueEmail("cap.two"));
        assertThat(adminCount()).isEqualTo(2);

        AdminSeedOutcome outcome = seeder.seed(uniqueEmail("cap.third.admin"), "Passw0rd123", "Third");

        assertThat(outcome).isEqualTo(AdminSeedOutcome.SKIPPED_ADMIN_CAP_REACHED);
        assertThat(adminCount()).isEqualTo(2);
    }

    /**
     * Race regression for the two-admin cap under concurrent seeders: with one
     * admin already present, two threads call seed() at the same moment with
     * different emails. Exactly one call must see SEEDED and the other
     * SKIPPED_ADMIN_CAP_REACHED, leaving exactly two admins. Repeated 10 times
     * so a lost race actually shows up. This test class is intentionally not
     * transactional: every seed() call opens its own transaction, mirroring
     * multiple application instances starting together.
     */
    @Test
    void concurrentSeedCallsRespectAdminCap() throws Exception {
        for (int iteration = 1; iteration <= 10; iteration++) {
            userRepository.deleteAll();
            persistAdmin(uniqueEmail("race.existing." + iteration));
            assertThat(adminCount()).isEqualTo(1);

            String emailA = uniqueEmail("race.a." + iteration);
            String emailB = uniqueEmail("race.b." + iteration);

            List<AdminSeedOutcome> outcomes = raceTwoSeeds(emailA, emailB);

            assertThat(outcomes)
                    .as("iteration %d outcomes", iteration)
                    .containsExactlyInAnyOrder(
                            AdminSeedOutcome.SEEDED, AdminSeedOutcome.SKIPPED_ADMIN_CAP_REACHED);
            assertThat(adminCount())
                    .as("iteration %d admin count", iteration)
                    .isEqualTo(2);
        }
    }

    /** Runs two seed() calls concurrently, released together by a latch. */
    private List<AdminSeedOutcome> raceTwoSeeds(String emailA, String emailB) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<AdminSeedOutcome> outcomes = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        try {
            for (String email : List.of(emailA, emailB)) {
                pool.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(10, TimeUnit.SECONDS)) {
                            failure.compareAndSet(null, new IllegalStateException("start latch timed out"));
                            return;
                        }
                        outcomes.add(seeder.seed(email, "Passw0rd123", "Racer"));
                    } catch (Exception e) {
                        failure.compareAndSet(null, e);
                    }
                });
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            pool.shutdown();
            if (!pool.awaitTermination(60, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                throw new IllegalStateException("seed tasks did not finish in time");
            }
            if (failure.get() != null) {
                throw failure.get();
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void seedLogsNeverContainEmailOrPassword() {
        Logger logger = (Logger) LoggerFactory.getLogger(AdminSeeder.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            String email = uniqueEmail("log.privacy");
            String password = "Passw0rd123";
            assertThat(seeder.seed(email, password, "Admin")).isEqualTo(AdminSeedOutcome.SEEDED);
            assertThat(seeder.seed(email, "Passw0rd456", "Admin")).isEqualTo(AdminSeedOutcome.SKIPPED_DUPLICATE);

            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage()).doesNotContain(email, password);
                if (event.getArgumentArray() != null) {
                    assertThat(event.getArgumentArray()).doesNotContain(email, password);
                }
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static String uniqueEmail(String localPart) {
        return localPart + "." + UUID.randomUUID() + "@example.com";
    }
}
