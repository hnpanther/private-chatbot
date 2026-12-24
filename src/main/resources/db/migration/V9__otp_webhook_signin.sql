-- Phase 14: One-Time Password (OTP) Sign-In via Webhook
-- Adds normalized mobile numbers and per-user OTP mode to users, optional group-level
-- second-step enforcement on roles, and durable hashed OTP challenges in otp_challenges.

ALTER TABLE users ADD COLUMN IF NOT EXISTS mobile VARCHAR(20);
ALTER TABLE users ADD COLUMN IF NOT EXISTS otp_mode VARCHAR(20) NOT NULL DEFAULT 'NONE';

CREATE UNIQUE INDEX IF NOT EXISTS uq_users_mobile ON users (mobile);

ALTER TABLE roles ADD COLUMN IF NOT EXISTS require_otp_second_step BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS otp_challenges (
    id                 VARCHAR(36)  PRIMARY KEY,
    user_id            BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    session_id         VARCHAR(128) NOT NULL,
    purpose            VARCHAR(20)  NOT NULL,
    code_hash          VARCHAR(128) NOT NULL,
    masked_destination VARCHAR(64),
    attempts           INTEGER      NOT NULL DEFAULT 0,
    max_attempts       INTEGER      NOT NULL DEFAULT 5,
    created_at         TIMESTAMP    NOT NULL,
    expires_at         TIMESTAMP    NOT NULL,
    consumed_at        TIMESTAMP,
    cancelled          BOOLEAN      NOT NULL DEFAULT FALSE
);

CREATE INDEX IF NOT EXISTS idx_otp_challenges_user_created
    ON otp_challenges (user_id, created_at);

CREATE INDEX IF NOT EXISTS idx_otp_challenges_session_active
    ON otp_challenges (session_id, consumed_at, cancelled);
