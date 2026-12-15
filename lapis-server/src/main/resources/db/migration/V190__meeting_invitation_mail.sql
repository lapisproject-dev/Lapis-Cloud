-- V1.9.374 (meeting invitation by e-mail, wave 2): V1..V189 are untouched (V189 is already pushed, so it is NOT extended in place).
-- Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL, no partial indexes.
--   * meeting_invitation_dispatch: one send job per Sitzung with the frozen subject/body and snapshot. active_slot / initial_slot are nullable
--     UNIQUE columns standing in for partial indexes: at most one active (QUEUED/SENDING) dispatch and at most one INITIAL dispatch per meeting.
--   * meeting_invitation_delivery: one row per recipient (no address stored: the worker reads it at send time).
--   * organization_settings: instance switch (default FALSE) plus the statute acknowledgement, written only by MeetingInvitationMailSwitch.
--   * audit_log_entry.entity_type: V189's list copied verbatim plus MEETING_INVITATION.
CREATE TABLE IF NOT EXISTS meeting_invitation_dispatch (
    id UUID NOT NULL PRIMARY KEY,
    meeting_id UUID NOT NULL,
    kind VARCHAR(7) NOT NULL,
    status VARCHAR(7) NOT NULL,
    active_slot UUID NULL,
    initial_slot UUID NULL,
    client_request_id UUID NOT NULL,
    preview_hash VARCHAR(64) NOT NULL,
    subject VARCHAR(160) NOT NULL,
    body_text TEXT NOT NULL,
    snapshot_title VARCHAR(300) NOT NULL,
    snapshot_scheduled_at TIMESTAMP NOT NULL,
    snapshot_location VARCHAR(300) NULL,
    snapshot_format VARCHAR(9) NOT NULL,
    snapshot_agenda_hash VARCHAR(64) NOT NULL,
    changed_fields VARCHAR(60) NULL,
    recipient_count INT NOT NULL,
    skipped_no_address INT NOT NULL,
    unverified_count INT NOT NULL,
    created_by UUID NOT NULL,
    created_at TIMESTAMP NOT NULL,
    started_at TIMESTAMP NULL,
    finished_at TIMESTAMP NULL,
    CONSTRAINT fk_mid_meeting FOREIGN KEY (meeting_id) REFERENCES meeting (id),
    CONSTRAINT fk_mid_created_by FOREIGN KEY (created_by) REFERENCES member (id),
    CONSTRAINT chk_mid_kind CHECK (kind IN ('INITIAL', 'UPDATE')),
    CONSTRAINT chk_mid_status CHECK (status IN ('QUEUED', 'SENDING', 'DONE')),
    CONSTRAINT chk_mid_format CHECK (snapshot_format IN ('IN_PERSON', 'ONLINE', 'HYBRID')),
    CONSTRAINT chk_mid_active_slot CHECK ((status = 'DONE' AND active_slot IS NULL) OR (status <> 'DONE' AND active_slot IS NOT NULL AND active_slot = meeting_id)),
    CONSTRAINT chk_mid_initial_slot CHECK ((kind = 'INITIAL' AND initial_slot IS NOT NULL AND initial_slot = meeting_id) OR (kind = 'UPDATE' AND initial_slot IS NULL)),
    CONSTRAINT uq_mid_active_slot UNIQUE (active_slot),
    CONSTRAINT uq_mid_initial_slot UNIQUE (initial_slot),
    CONSTRAINT uq_mid_client_request UNIQUE (client_request_id)
);
CREATE INDEX IF NOT EXISTS idx_mid_meeting ON meeting_invitation_dispatch (meeting_id);
CREATE INDEX IF NOT EXISTS idx_mid_status ON meeting_invitation_dispatch (status, created_at);
CREATE TABLE IF NOT EXISTS meeting_invitation_delivery (
    id UUID NOT NULL PRIMARY KEY,
    dispatch_id UUID NOT NULL,
    member_id UUID NOT NULL,
    status VARCHAR(18) NOT NULL,
    unverified BOOLEAN NOT NULL DEFAULT FALSE,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP NULL,
    claimed_at TIMESTAMP NULL,
    sent_at TIMESTAMP NULL,
    error_class VARCHAR(24) NULL,
    CONSTRAINT fk_mide_dispatch FOREIGN KEY (dispatch_id) REFERENCES meeting_invitation_dispatch (id),
    CONSTRAINT fk_mide_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT uq_mide_dispatch_member UNIQUE (dispatch_id, member_id),
    CONSTRAINT chk_mide_status CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED_NO_ADDRESS', 'SKIPPED_INELIGIBLE',
                                                 'INTERRUPTED', 'CANCELLED')),
    CONSTRAINT chk_mide_error_class CHECK (error_class IS NULL OR error_class IN
        ('TRANSIENT_EXHAUSTED', 'PERMANENT', 'DELIVERY_UNCERTAIN', 'INVALID_ADDRESS', 'INTERRUPTED'))
);
CREATE INDEX IF NOT EXISTS idx_mide_dispatch_status ON meeting_invitation_delivery (dispatch_id, status);
CREATE INDEX IF NOT EXISTS idx_mide_member ON meeting_invitation_delivery (member_id);
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS meeting_invitation_mail_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS meeting_invitation_statute_ack_at TIMESTAMP NULL;
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS meeting_invitation_statute_ack_by UUID NULL;
ALTER TABLE organization_settings DROP CONSTRAINT IF EXISTS fk_os_invitation_ack_by;
ALTER TABLE organization_settings ADD CONSTRAINT fk_os_invitation_ack_by FOREIGN KEY (meeting_invitation_statute_ack_by) REFERENCES member (id);
ALTER TABLE organization_settings DROP CONSTRAINT IF EXISTS chk_os_invitation_ack;
ALTER TABLE organization_settings ADD CONSTRAINT chk_os_invitation_ack
    CHECK ((meeting_invitation_statute_ack_at IS NULL) = (meeting_invitation_statute_ack_by IS NULL)
           AND (meeting_invitation_mail_enabled = FALSE OR meeting_invitation_statute_ack_at IS NOT NULL));
ALTER TABLE audit_log_entry DROP CONSTRAINT IF EXISTS chk_audit_log_entry_entity_type;
ALTER TABLE audit_log_entry
    ADD CONSTRAINT chk_audit_log_entry_entity_type
        CHECK (entity_type IN ('JOURNAL_ENTRY', 'PARTY_DONATION_VERDICT', 'RESOLUTION', 'BOARD_MEMBERSHIP',
                                'CONFERENCE_RECORDING', 'CONFERENCE_STREAM', 'CONFERENCE_STREAM_DESTINATION',
                                'CONFERENCE_ROOM', 'SOCIAL_POST', 'ORGANIZATION_SETTINGS', 'SEPA_MANDATE',
                                'SEPA_DEBIT_BATCH', 'DUNNING_NOTICE', 'MEMBER', 'PAYMENT_TRANSACTION', 'API_KEY',
                                'WEBHOOK_ENDPOINT', 'BANK_STATEMENT_IMPORT', 'ACCOUNTING_EXPORT_CONNECTION',
                                'ACCOUNTING_EXPORT_RUN', 'ACCOUNTING_EXPORT_MAPPING', 'CONTRIBUTION_RELIEF_REQUEST',
                                'TRAVEL_EXPENSE_REPORT', 'VOLUNTEER_ALLOWANCE_PAYMENT', 'VOLUNTEER_DECLARATION',
                                'BANK_ACCOUNT', 'OPEN_ITEM', 'OPEN_ITEM_NETTING', 'RECEIVABLE_DUNNING_NOTICE',
                                'DOCUMENT', 'DOCUMENT_FOLDER', 'ARTICLE', 'REGIONAL_CHAPTER', 'REGIONAL_CHAPTER_OFFICER',
                                'MEMBERSHIP_TIER', 'POLL', 'ENCOUNTER_SPACE', 'EVENT', 'EVENT_IMPORT',
                                'COMMITTEE_MEMBERSHIP', 'ARTICLE_IMPORT', 'ARTICLE_BULK_APPROVED',
                                'ARTICLE_IMPORT_IMAGES_APPLIED', 'MAILING_LIST', 'MAILING_MESSAGE', 'COMMITTEE',
                                'TRAVEL_EXPENSE_SEPA_BATCH', 'CARPOOL_PARTICIPATION', 'VIDEO_OVERLAY', 'AGREEMENT_TEXT', 'PULPIT_RECORDING',
                                'EVENT_CAPTURE', 'TRAVEL_EXPENSE_DOCUMENT', 'TENDER', 'EVENT_REGISTRATION_EXPORT', 'ATTACHED_IMAGE',
                                'PARTG_REPORT_SHEET', 'PARTG_REPORT_POSITION', 'LUPABB_SYNC_RUN', 'LUPABB_SYNC_CONFIG', 'MEETING_EVENT_LINK',
                                'MEETING_SESSION', 'DIRECT_MESSAGE_GROUP_SEND', 'PARTNER_SERVER', 'PARTNER_BLOCKLIST',
                                'ACTIVISM_ACTION', 'ACTIVISM_CONTRIBUTION', 'ACTIVISM_REPORT', 'ACTIVISM_SETTINGS',
                                'PARTG_REPORT_EXPORT',
                                'PARTG_REPORT_ANNEX', 'PARTG_REPORT_NOTES',
                                'PARTG_ACCOUNT_MAPPING', 'PARTG_UNIT_MODE', 'REGIONAL_CHAPTER_TREASURER',
                                'PARTG_INTRA_TRANSFER', 'PARTG_DONOR_COMBINATION',
                                'PARTG_REPORT_VERSION', 'PARTG_REPORT_DECLARATION', 'PARTG_REPORT_DEADLINE',
                                'PARTG_LARGE_DONOR_PROPOSAL',
                                'BULLETIN_NOTICE',
                                'CONFERENCE_ROOM_POLL',
                                'PARTG_REVIEWER_ACCESS',
                                'CARPOOL_FEDERATION_OPT_IN',
                                'CARPOOL_FEDERATION_FEED',
                                'MEETING_REWARD_POLICY', 'MEETING_REWARD_SETTLEMENT',
                                'AUCTION',
                                'AUCTION_FEDERATION_FEED',
                                'PRICE_ORACLE_REFERENCE_RATE', 'PRICE_ORACLE_CONVERSION',
                                'TRAVEL_EXPENSE_LTR_PAYOUT',
                                'DONATION',
                                'CARPOOL_TRANSLATION_CONSENT',
                                'MEETING', 'MEETING_SERIES', 'MEETING_INVITATION'));
