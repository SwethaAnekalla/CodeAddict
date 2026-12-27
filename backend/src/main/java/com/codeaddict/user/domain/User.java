package com.codeaddict.user.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Maps the Flyway-managed users table (V1). Column definitions mirror the SQL
 * exactly so that ddl-auto=validate can pass against the migrated schema.
 */
@Entity
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false, columnDefinition = "BIGINT UNSIGNED")
    private Long id;

    @Column(name = "account_key", nullable = false, unique = true, length = 32,
            columnDefinition = "CHAR(32)")
    private String accountKey;

    @Column(name = "email", unique = true, length = 254)
    private String email;

    @Column(name = "display_name", length = 60)
    private String displayName;

    @Column(name = "password_hash", length = 255)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false,
            columnDefinition = "ENUM('STUDENT','ADMIN')")
    private UserRole role;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false,
            columnDefinition = "ENUM('ACTIVE','DEACTIVATED','DELETED')")
    private UserStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "preferred_language",
            columnDefinition = "ENUM('JAVA','PYTHON')")
    private PreferredLanguage preferredLanguage;

    @org.hibernate.annotations.JdbcTypeCode(java.sql.Types.TINYINT)
    @Column(name = "daily_goal", columnDefinition = "TINYINT UNSIGNED")
    private Integer dailyGoal;

    @Column(name = "leaderboard_opt_in", nullable = false,
            columnDefinition = "BOOLEAN NOT NULL DEFAULT FALSE")
    private boolean leaderboardOptIn;

    @Column(name = "must_change_password", nullable = false,
            columnDefinition = "BOOLEAN NOT NULL DEFAULT FALSE")
    private boolean mustChangePassword;

    @org.hibernate.annotations.JdbcTypeCode(java.sql.Types.SMALLINT)
    @Column(name = "failed_login_count", nullable = false,
            columnDefinition = "SMALLINT UNSIGNED NOT NULL DEFAULT 0")
    private int failedLoginCount;

    @Column(name = "failed_login_window_start", columnDefinition = "DATETIME(3)")
    private LocalDateTime failedLoginWindowStart;

    @Column(name = "locked_until", columnDefinition = "DATETIME(3)")
    private LocalDateTime lockedUntil;

    @Column(name = "privacy_ack_at", columnDefinition = "DATETIME(3)")
    private LocalDateTime privacyAckAt;

    @Column(name = "created_at", nullable = false, columnDefinition = "DATETIME(3)")
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false, columnDefinition = "DATETIME(3)")
    private LocalDateTime updatedAt;

    @Column(name = "deleted_at", columnDefinition = "DATETIME(3)")
    private LocalDateTime deletedAt;

    public User() {
        // JPA
    }

    public Long getId() {
        return id;
    }

    public String getAccountKey() {
        return accountKey;
    }

    public void setAccountKey(String accountKey) {
        this.accountKey = accountKey;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public UserRole getRole() {
        return role;
    }

    public void setRole(UserRole role) {
        this.role = role;
    }

    public UserStatus getStatus() {
        return status;
    }

    public void setStatus(UserStatus status) {
        this.status = status;
    }

    public PreferredLanguage getPreferredLanguage() {
        return preferredLanguage;
    }

    public void setPreferredLanguage(PreferredLanguage preferredLanguage) {
        this.preferredLanguage = preferredLanguage;
    }

    public Integer getDailyGoal() {
        return dailyGoal;
    }

    public void setDailyGoal(Integer dailyGoal) {
        this.dailyGoal = dailyGoal;
    }

    public boolean isLeaderboardOptIn() {
        return leaderboardOptIn;
    }

    public void setLeaderboardOptIn(boolean leaderboardOptIn) {
        this.leaderboardOptIn = leaderboardOptIn;
    }

    public boolean isMustChangePassword() {
        return mustChangePassword;
    }

    public void setMustChangePassword(boolean mustChangePassword) {
        this.mustChangePassword = mustChangePassword;
    }

    public int getFailedLoginCount() {
        return failedLoginCount;
    }

    public void setFailedLoginCount(int failedLoginCount) {
        this.failedLoginCount = failedLoginCount;
    }

    public LocalDateTime getFailedLoginWindowStart() {
        return failedLoginWindowStart;
    }

    public void setFailedLoginWindowStart(LocalDateTime failedLoginWindowStart) {
        this.failedLoginWindowStart = failedLoginWindowStart;
    }

    public LocalDateTime getLockedUntil() {
        return lockedUntil;
    }

    public void setLockedUntil(LocalDateTime lockedUntil) {
        this.lockedUntil = lockedUntil;
    }

    public LocalDateTime getPrivacyAckAt() {
        return privacyAckAt;
    }

    public void setPrivacyAckAt(LocalDateTime privacyAckAt) {
        this.privacyAckAt = privacyAckAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public LocalDateTime getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(LocalDateTime deletedAt) {
        this.deletedAt = deletedAt;
    }
}
