package com.codeaddict.user.service;

import com.codeaddict.common.util.AccountKeys;
import com.codeaddict.user.domain.User;
import com.codeaddict.user.domain.UserRole;
import com.codeaddict.user.domain.UserStatus;
import com.codeaddict.user.persistence.UserRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Seeds at most one ADMIN user per environment-provided identity, and never
 * more than two ADMINs in total. Missing inputs are warned about and skipped;
 * the password value is never logged or otherwise echoed anywhere.
 */
@Component
public class AdminSeeder implements ApplicationRunner {

    static final int MAX_ADMINS = 2;
    private static final Logger LOG = LoggerFactory.getLogger(AdminSeeder.class);

    private final AdminProperties properties;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    public AdminSeeder(AdminProperties properties,
                       UserRepository userRepository,
                       PasswordEncoder passwordEncoder) {
        this.properties = properties;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed(properties.getEmail(), properties.getPassword(), properties.getName());
    }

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

    static boolean isValidPassword(String password) {
        int length = password.length();
        if (length < 8 || length > 128) {
            return false;
        }
        return password.chars().anyMatch(Character::isDigit);
    }
}
