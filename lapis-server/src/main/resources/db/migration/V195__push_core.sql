-- V1.9.379 (push core, web and server): V1..V194 are untouched (already pushed, so none is extended in place).
-- Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL, no partial indexes and no data migration.
--   * push_device: one row per registered browser or app. token_sealed is a SecretBox value (AAD push_device:<id>:token_sealed),
--     token_hash is the SHA-256 (hex) of the endpoint or FCM token. session_id has deliberately NO foreign key, so that the
--     purge of expired sessions can never be blocked.
--   * push_outbox: at most one open row per device (UNIQUE instead of a partial index). A row is DELETED after success or
--     final failure, there is no terminal status. rearm = a new message arrived while the row was SENDING.
--   * organization_settings.push_enabled: the instance switch, default off, written only by PushEnabledSwitch.
CREATE TABLE IF NOT EXISTS push_device (
    id UUID NOT NULL PRIMARY KEY,
    member_id UUID NOT NULL,
    session_id UUID NOT NULL,
    channel VARCHAR(8) NOT NULL,
    label VARCHAR(10) NOT NULL,
    token_sealed VARCHAR(4096) NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    last_notified_at TIMESTAMP NULL,
    last_success_at TIMESTAMP NULL,
    failure_count INT NOT NULL DEFAULT 0,
    disabled_at TIMESTAMP NULL,
    CONSTRAINT fk_push_device_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT uq_push_device_token_hash UNIQUE (token_hash),
    CONSTRAINT chk_push_device_channel CHECK (channel IN ('WEB', 'FCM')),
    CONSTRAINT chk_push_device_label CHECK (label IN ('CHROMIUM', 'FIREFOX', 'SAFARI', 'EDGE', 'APP')),
    CONSTRAINT chk_push_device_channel_label CHECK ((channel = 'FCM' AND label = 'APP') OR (channel = 'WEB' AND label <> 'APP')),
    CONSTRAINT chk_push_device_failures CHECK (failure_count >= 0)
);
CREATE INDEX IF NOT EXISTS idx_push_device_member ON push_device (member_id);
CREATE INDEX IF NOT EXISTS idx_push_device_session ON push_device (session_id);

CREATE TABLE IF NOT EXISTS push_outbox (
    id UUID NOT NULL PRIMARY KEY,
    device_id UUID NOT NULL,
    created_at TIMESTAMP NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP NOT NULL,
    status VARCHAR(8) NOT NULL,
    claimed_at TIMESTAMP NULL,
    rearm BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT fk_push_outbox_device FOREIGN KEY (device_id) REFERENCES push_device (id),
    CONSTRAINT uq_push_outbox_device UNIQUE (device_id),
    CONSTRAINT chk_push_outbox_status CHECK (status IN ('QUEUED', 'SENDING')),
    CONSTRAINT chk_push_outbox_claim CHECK ((status = 'SENDING' AND claimed_at IS NOT NULL) OR (status = 'QUEUED' AND claimed_at IS NULL)),
    CONSTRAINT chk_push_outbox_attempts CHECK (attempts BETWEEN 0 AND 5)
);
CREATE INDEX IF NOT EXISTS idx_push_outbox_due ON push_outbox (status, next_attempt_at);

ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS push_enabled BOOLEAN NOT NULL DEFAULT FALSE;
