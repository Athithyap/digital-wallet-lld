-- V2: login is phone + 6-digit PIN, with lockout after repeated wrong PINs.
-- (V1 is never edited once it may have been applied anywhere — always add a new migration.)

ALTER TABLE users RENAME COLUMN password_hash TO pin_hash;

ALTER TABLE users
    ADD COLUMN failed_pin_attempts INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN locked_until        TIMESTAMPTZ,
    ADD CONSTRAINT ck_users_failed_pin_attempts_non_negative CHECK (failed_pin_attempts >= 0);
