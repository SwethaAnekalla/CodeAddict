package com.codeaddict.user.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.codeaddict.common.util.AccountKeys;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs the real application (Flyway V1 + ddl-auto=validate + seeder) against a
 * throwaway mysql:8.0 container. The Docker MySQL on localhost:3307 is never
 * touched.
 */
@SpringBootTest(properties = {
        "admin.email=",
        "admin.password=",
        "admin.name="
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
        // Reaching this point means Flyway V1 ran and Hibernate validated the entity
        // against the migrated users table (ddl-auto=validate).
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

    private static String uniqueEmail(String localPart) {
        return localPart + "." + UUID.randomUUID() + "@example.com";
    }
}
