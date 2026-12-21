-- V1.9.380 (group chats, part 1a, server): V1..V195 are untouched (already pushed, so none is extended in place).
-- Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL, no partial indexes (a "slot" column plus UNIQUE replaces
-- each one: NULLs never collide), no ON DELETE CASCADE, no data migration.
--   * chat_group: a group. dissolved_at set = dissolved (purged after 30 days by GroupChatRetention).
--   * chat_group_message: TEXT or SYSTEM. A SYSTEM row stores only the event code, never text. A retracted, hidden or erased TEXT row keeps its
--     row with an empty body.
--   * chat_group_member: one row per membership period. active_group_id = group_id while the membership is open, NULL afterwards, so that
--     UNIQUE (active_group_id, member_id) allows at most one OPEN membership per person and group (and any number of closed ones).
--   * chat_group_invitation: pending_group_id = group_id while PENDING (same slot trick: one open invitation per person and group).
--   * chat_group_report: a report of a message; escalated_to_board is frozen when it is created (the sender then was OWNER or MODERATOR).
--   * organization_settings.group_chat_enabled: the instance switch, default off, written only by GroupChatSwitch.
--   * audit_log_entry.entity_type: V194's list copied verbatim plus CHAT_GROUP.
CREATE TABLE IF NOT EXISTS chat_group (
    id UUID NOT NULL PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    created_by UUID NOT NULL,
    created_at TIMESTAMP NOT NULL,
    dissolved_at TIMESTAMP NULL,
    CONSTRAINT fk_chat_group_created_by FOREIGN KEY (created_by) REFERENCES member (id),
    CONSTRAINT chk_chat_group_name CHECK (CHAR_LENGTH(TRIM(name)) BETWEEN 1 AND 100)
);
CREATE INDEX IF NOT EXISTS idx_chat_group_dissolved ON chat_group (dissolved_at);

CREATE TABLE IF NOT EXISTS chat_group_message (
    id UUID NOT NULL PRIMARY KEY,
    group_id UUID NOT NULL,
    sender_id UUID NULL,
    kind VARCHAR(6) NOT NULL,
    system_event VARCHAR(17) NULL,
    subject_member_id UUID NULL,
    body VARCHAR(10000) NOT NULL,
    sent_at TIMESTAMP NOT NULL,
    redacted_at TIMESTAMP NULL,
    redaction VARCHAR(9) NULL,
    CONSTRAINT fk_chat_group_message_group FOREIGN KEY (group_id) REFERENCES chat_group (id),
    CONSTRAINT fk_chat_group_message_sender FOREIGN KEY (sender_id) REFERENCES member (id),
    CONSTRAINT fk_chat_group_message_subject FOREIGN KEY (subject_member_id) REFERENCES member (id),
    CONSTRAINT chk_chat_group_message_kind CHECK (kind IN ('TEXT', 'SYSTEM')),
    CONSTRAINT chk_chat_group_message_event CHECK (system_event IS NULL OR system_event IN ('CREATED', 'JOINED', 'LEFT', 'REMOVED', 'OWNER_TRANSFERRED')),
    CONSTRAINT chk_chat_group_message_redaction CHECK (redaction IS NULL OR redaction IN ('RETRACTED', 'MODERATED', 'ERASED')),
    CONSTRAINT chk_chat_group_message_shape CHECK (
        (kind = 'TEXT' AND sender_id IS NOT NULL AND system_event IS NULL AND subject_member_id IS NULL)
        OR (kind = 'SYSTEM' AND system_event IS NOT NULL AND subject_member_id IS NOT NULL AND body = '')),
    CONSTRAINT chk_chat_group_message_redacted CHECK (
        (redacted_at IS NULL AND redaction IS NULL) OR (redacted_at IS NOT NULL AND redaction IS NOT NULL AND body = '')),
    CONSTRAINT chk_chat_group_message_body CHECK (kind = 'SYSTEM' OR redacted_at IS NOT NULL OR CHAR_LENGTH(body) > 0)
);
CREATE INDEX IF NOT EXISTS idx_chat_group_message_page ON chat_group_message (group_id, sent_at, id);
CREATE INDEX IF NOT EXISTS idx_chat_group_message_sender ON chat_group_message (sender_id);

CREATE TABLE IF NOT EXISTS chat_group_member (
    id UUID NOT NULL PRIMARY KEY,
    group_id UUID NOT NULL,
    member_id UUID NOT NULL,
    role VARCHAR(9) NOT NULL,
    joined_at TIMESTAMP NOT NULL,
    left_at TIMESTAMP NULL,
    left_reason VARCHAR(9) NULL,
    active_group_id UUID NULL,
    last_read_message_id UUID NULL,
    last_read_sent_at TIMESTAMP NULL,
    muted BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT fk_chat_group_member_group FOREIGN KEY (group_id) REFERENCES chat_group (id),
    CONSTRAINT fk_chat_group_member_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT fk_chat_group_member_read FOREIGN KEY (last_read_message_id) REFERENCES chat_group_message (id),
    CONSTRAINT chk_chat_group_member_role CHECK (role IN ('OWNER', 'MODERATOR', 'MEMBER')),
    CONSTRAINT chk_chat_group_member_reason CHECK (left_reason IS NULL OR left_reason IN ('LEFT', 'REMOVED', 'ERASED', 'DISSOLVED')),
    CONSTRAINT chk_chat_group_member_open CHECK (
        (left_at IS NULL AND left_reason IS NULL AND active_group_id IS NOT NULL AND active_group_id = group_id)
        OR (left_at IS NOT NULL AND left_reason IS NOT NULL AND active_group_id IS NULL)),
    CONSTRAINT chk_chat_group_member_read CHECK (
        (last_read_message_id IS NULL AND last_read_sent_at IS NULL)
        OR (last_read_message_id IS NOT NULL AND last_read_sent_at IS NOT NULL)),
    CONSTRAINT uq_chat_group_member_active UNIQUE (active_group_id, member_id)
);
CREATE INDEX IF NOT EXISTS idx_chat_group_member_member ON chat_group_member (member_id);
CREATE INDEX IF NOT EXISTS idx_chat_group_member_group ON chat_group_member (group_id, left_at);

CREATE TABLE IF NOT EXISTS chat_group_invitation (
    id UUID NOT NULL PRIMARY KEY,
    group_id UUID NOT NULL,
    inviter_id UUID NOT NULL,
    invitee_id UUID NOT NULL,
    created_at TIMESTAMP NOT NULL,
    responded_at TIMESTAMP NULL,
    status VARCHAR(9) NOT NULL,
    pending_group_id UUID NULL,
    CONSTRAINT fk_chat_group_invitation_group FOREIGN KEY (group_id) REFERENCES chat_group (id),
    CONSTRAINT fk_chat_group_invitation_inviter FOREIGN KEY (inviter_id) REFERENCES member (id),
    CONSTRAINT fk_chat_group_invitation_invitee FOREIGN KEY (invitee_id) REFERENCES member (id),
    CONSTRAINT chk_chat_group_invitation_status CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'WITHDRAWN')),
    CONSTRAINT chk_chat_group_invitation_open CHECK (
        (status = 'PENDING' AND responded_at IS NULL AND pending_group_id IS NOT NULL AND pending_group_id = group_id)
        OR (status <> 'PENDING' AND responded_at IS NOT NULL AND pending_group_id IS NULL)),
    CONSTRAINT chk_chat_group_invitation_self CHECK (inviter_id <> invitee_id),
    CONSTRAINT uq_chat_group_invitation_pending UNIQUE (pending_group_id, invitee_id)
);
CREATE INDEX IF NOT EXISTS idx_chat_group_invitation_invitee ON chat_group_invitation (invitee_id, status);
CREATE INDEX IF NOT EXISTS idx_chat_group_invitation_group ON chat_group_invitation (group_id);

CREATE TABLE IF NOT EXISTS chat_group_report (
    id UUID NOT NULL PRIMARY KEY,
    message_id UUID NOT NULL,
    reporter_id UUID NOT NULL,
    reason VARCHAR(10) NOT NULL,
    escalated_to_board BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    resolved_at TIMESTAMP NULL,
    resolved_by UUID NULL,
    CONSTRAINT fk_chat_group_report_message FOREIGN KEY (message_id) REFERENCES chat_group_message (id),
    CONSTRAINT fk_chat_group_report_reporter FOREIGN KEY (reporter_id) REFERENCES member (id),
    CONSTRAINT fk_chat_group_report_resolver FOREIGN KEY (resolved_by) REFERENCES member (id),
    CONSTRAINT chk_chat_group_report_reason CHECK (reason IN ('SPAM', 'HARASSMENT', 'ILLEGAL', 'OTHER')),
    CONSTRAINT chk_chat_group_report_resolved CHECK (
        (resolved_at IS NULL AND resolved_by IS NULL) OR (resolved_at IS NOT NULL AND resolved_by IS NOT NULL)),
    CONSTRAINT uq_chat_group_report UNIQUE (message_id, reporter_id)
);
CREATE INDEX IF NOT EXISTS idx_chat_group_report_open ON chat_group_report (escalated_to_board, resolved_at);

ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS group_chat_enabled BOOLEAN NOT NULL DEFAULT FALSE;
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
                                'MEETING', 'MEETING_SERIES', 'MEETING_INVITATION', 'MEETING_MINORITY_REQUEST',
                                'MEMBER_INVITATION_CONSENT',
                                'CHAT_GROUP'));
