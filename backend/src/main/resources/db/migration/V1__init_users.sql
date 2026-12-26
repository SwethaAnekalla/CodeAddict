-- CodeAddict V1: users table, exactly as specified in the TDD database design (17 columns).
CREATE TABLE users (
    id                   BIGINT UNSIGNED     NOT NULL AUTO_INCREMENT PRIMARY KEY,
    account_key          CHAR(32)            NOT NULL UNIQUE,
    email                VARCHAR(254)        NULL UNIQUE,
    display_name         VARCHAR(60)         NULL,
    password_hash        VARCHAR(255)        NULL,
    role                 ENUM('STUDENT','ADMIN')                        NOT NULL,
    status               ENUM('ACTIVE','DEACTIVATED','DELETED')          NOT NULL,
    preferred_language   ENUM('JAVA','PYTHON')                          NULL,
    daily_goal           TINYINT UNSIGNED    NULL,
    leaderboard_opt_in   BOOLEAN             NOT NULL DEFAULT FALSE,
    must_change_password BOOLEAN             NOT NULL DEFAULT FALSE,
    failed_login_count   SMALLINT UNSIGNED   NOT NULL DEFAULT 0,
    locked_until         DATETIME(3)         NULL,
    privacy_ack_at       DATETIME(3)         NULL,
    created_at           DATETIME(3)         NOT NULL,
    updated_at           DATETIME(3)         NOT NULL,
    deleted_at           DATETIME(3)         NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;
