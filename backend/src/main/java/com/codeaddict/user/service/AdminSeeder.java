package com.codeaddict.user.service;

import com.codeaddict.common.util.AccountKeys;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Seeds at most one ADMIN user per environment-provided identity, and never
 * more than two ADMINs in total — including when several application
 * instances start at the same time.
 *
 * Concurrency: the duplicate check, the admin count and the insert all run in
 * one READ_COMMITTED transaction that begins by taking an exclusive row lock
 * on admin_seed_lock (id = 1) with SELECT ... FOR UPDATE. The first instance
 * to grab that row commits its decision; every other instance then re-reads
 * committed state under the same lock before deciding, so the two-admin cap
 * can never be exceeded. Missing inputs are warned about and skipped; the
 * password value is never logged or otherwise echoed anywhere.
 */
@Component
public class AdminSeeder implements ApplicationRunner {

    static final int MAX_ADMINS = 2;
    private static final Logger LOG = LoggerFactory.getLogger(AdminSeeder.class);
    private static final String LOCK_SQL =
            "SELECT id FROM admin_seed_lock WHERE id = 1 FOR UPDATE";

    private final AdminProperties properties;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JdbcTemplate jdbcTemplate;

    public AdminSeeder(AdminProperties properties,
                       UserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       JdbcTemplate jdbcTemplate) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void run(ApplicationArguments args) {
        seed(properties.getEmail(), properties.getPassword(), properties.getName());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminSeedOutcome seed(String rawEmail, String rawPassword, String rawName) {
        String email = rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
        String password = rawPassword == null ? "" : rawPassword;
        String name = rawName == null || rawName.isBlank() ? "Admin" : rawName.trim();

        if (email.isBlank() || password.isBlank()) {
            LOG.warn("Admin seed skipped: ADMIN_EMAIL and ADMIN_PASSWORD must both be provided.");
            return AdminSeedOutcome.SKIPPED_MISSING_INPUT;
        }
        if (!isValidPassword(password)) {
            LOG.warn("Admin seed skipped: ADMIN_PASSWORD must be 8-128 characters and contain a digit.");
            return AdminSeedOutcome.SKIPPED_INVALID_PASSWORD;
        }

        acquireSeedLock();

        if (userRepository.existsByEmail(email)) {
            LOG.warn("Admin seed skipped: an account with email {} already exists.", email);
            return AdminSeedOutcome.SKIPPED_DUPLICATE;
        }
        if (userRepository.countByRole(UserRole.ADMIN) >= MAX_ADMINS) {
            LOG.warn("Admin seed skipped: at most {} admin accounts are allowed.", MAX_ADMINS);
            return AdminSeedOutcome.SKIPPED_ADMIN_CAP_REACHED;
        }

        User admin = new User();
        admin.setAccountKey(AccountKeys.newAccountKey());
        admin.setEmail(email);
        admin.setDisplayName(name);
        admin.setPasswordHash(passwordEncoder.encode(password));
        admin.setRole(UserRole.ADMIN);
        admin.setStatus(UserStatus.ACTIVE);
        admin.setLeaderboardOptIn(false);
        admin.setMustChangePassword(false);
        admin.setFailedLoginCount(0);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        admin.setCreatedAt(now);
        admin.setUpdatedAt(now);
        userRepository.save(admin);
        LOG.info("Seeded admin account for {}.", email);
        return AdminSeedOutcome.SEEDED;
    }

    /**
     * Serializes seeding across instances. A missing lock row is a hard
     * failure: proceeding without the mutex could break the admin cap, so we
     * abort loudly instead of continuing unlocked.
     */
    private void acquireSeedLock() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(LOCK_SQL);
        if (rows == null || rows.isEmpty()) {
            throw new IllegalStateException(
                    "admin_seed_lock row id=1 is missing; refusing to seed without the mutex "
                            + "(verify Flyway V2 ran against this database)");
        }
    }

    static boolean isValidPassword(String password) {
        int length = password.length();
        if (length < 8 || length > 128) {
            return false;
        }
        return password.chars().anyMatch(Character::isDigit);
    }
}
