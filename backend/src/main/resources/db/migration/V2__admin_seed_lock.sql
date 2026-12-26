-- V2: single-row mutex table used to serialize admin seeding across app
-- instances. The seeder takes SELECT ... FOR UPDATE on id = 1 before reading
-- the admin count or inserting; the INSERT below guarantees that row exists.
CREATE TABLE admin_seed_lock (
    id   TINYINT UNSIGNED NOT NULL PRIMARY KEY,
    note VARCHAR(64)      NOT NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

INSERT INTO admin_seed_lock (id, note) VALUES (1, 'global admin seed mutex');
