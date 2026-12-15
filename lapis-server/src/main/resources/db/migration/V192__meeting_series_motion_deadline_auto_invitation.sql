-- V1.9.376 (meeting series, wave 2b: motion deadline and automatic invitation): V1..V191 are untouched (V191 is already pushed, so it is NOT extended in place).
-- Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL, no partial indexes.
--   * meeting_series.motion_deadline_days: days before the Sitzung until which a main motion may be scheduled (NULL = no motion deadline).
--   * meeting_series.auto_invitation_enabled / auto_invitation_buffer_days: the series poller dispatches the invitation by e-mail on its own,
--     buffer days before notice_deadline (needs notice_days).
--   * meeting.motion_deadline: frozen when the Sitzung is created (decision 5), moved together with notice_deadline.
--   * motion.scheduled_urgent_reason: reason of an urgent scheduling after the deadline (procedural note, no member reference).
--   * meeting_invitation_dispatch.created_by becomes nullable: NULL = dispatched by the system (automatic = TRUE), enforced by a CHECK.
ALTER TABLE meeting_series ADD COLUMN IF NOT EXISTS motion_deadline_days INT NULL;
ALTER TABLE meeting_series ADD COLUMN IF NOT EXISTS auto_invitation_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE meeting_series ADD COLUMN IF NOT EXISTS auto_invitation_buffer_days INT NOT NULL DEFAULT 2;
ALTER TABLE meeting_series DROP CONSTRAINT IF EXISTS chk_meeting_series_motion_deadline_days;
ALTER TABLE meeting_series ADD CONSTRAINT chk_meeting_series_motion_deadline_days
    CHECK (motion_deadline_days IS NULL OR (motion_deadline_days BETWEEN 1 AND 90));
ALTER TABLE meeting_series DROP CONSTRAINT IF EXISTS chk_meeting_series_auto_buffer;
ALTER TABLE meeting_series ADD CONSTRAINT chk_meeting_series_auto_buffer CHECK (auto_invitation_buffer_days BETWEEN 0 AND 14);
ALTER TABLE meeting_series DROP CONSTRAINT IF EXISTS chk_meeting_series_auto_needs_notice;
ALTER TABLE meeting_series ADD CONSTRAINT chk_meeting_series_auto_needs_notice
    CHECK (auto_invitation_enabled = FALSE OR notice_days IS NOT NULL);

ALTER TABLE meeting ADD COLUMN IF NOT EXISTS motion_deadline DATE NULL;
ALTER TABLE motion ADD COLUMN IF NOT EXISTS scheduled_urgent_reason VARCHAR(1000) NULL;

ALTER TABLE meeting_invitation_dispatch ALTER COLUMN created_by DROP NOT NULL;
ALTER TABLE meeting_invitation_dispatch ADD COLUMN IF NOT EXISTS automatic BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE meeting_invitation_dispatch DROP CONSTRAINT IF EXISTS chk_mid_automatic;
ALTER TABLE meeting_invitation_dispatch ADD CONSTRAINT chk_mid_automatic
    CHECK ((automatic = TRUE AND created_by IS NULL) OR (automatic = FALSE AND created_by IS NOT NULL));
