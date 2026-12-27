-- V3: fixed first-failure timestamp for the 10-minute login lockout window
-- (BRD FR-002). updated_at changes on every write and locked_until holds lock
-- expiry, so neither can represent the start of a non-rolling failure window.
ALTER TABLE users
    ADD COLUMN failed_login_window_start DATETIME(3) NULL AFTER failed_login_count;
