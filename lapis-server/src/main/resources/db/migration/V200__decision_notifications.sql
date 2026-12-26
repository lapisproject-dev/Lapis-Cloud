-- V1.9.396 (notifications for decisions, audit wave 9: F01, F02, F03). V1..V199 are untouched (V199 is already pushed, so it is not
-- extended in place). Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL, no partial indexes, no data migration.
--   * closes_at (vote, election, systemic_consensus): the optional voting deadline, wall-clock time in the organization zone (class B).
--     NULL = no deadline (the behaviour of every row that exists today).
--   * notice_delivery: the ledger of the e-mail and push notices (decision opened / reminder, meeting / event / shift reminder). The
--     UNIQUE key makes a notice happen at most once per (kind, reference, slot, recipient). No address is stored. PENDING rows of a
--     restored bundle become RESTORED (RestoreQueueNeutralization).
--   * member_notification_setting: a member's own switches per category and channel; a missing row means "on".
--   * meeting_rsvp: the member's own "I come / I do not come / maybe", independent of the attendance of the meeting.
--   * push_outbox.categories: bit mask (1 messages, 2 decisions, 4 appointments), OR-ed when notifications are coalesced;
--     push_outbox.deliver_until: after this instant (UTC) the notification is worthless and is dropped.
--   * organization_settings.decision_notices_enabled / appointment_reminders_enabled: instance switches, default off.
ALTER TABLE vote ADD COLUMN IF NOT EXISTS closes_at TIMESTAMP NULL;
ALTER TABLE election ADD COLUMN IF NOT EXISTS closes_at TIMESTAMP NULL;
ALTER TABLE systemic_consensus ADD COLUMN IF NOT EXISTS closes_at TIMESTAMP NULL;
CREATE INDEX IF NOT EXISTS idx_vote_status_closes ON vote (status, closes_at);
CREATE INDEX IF NOT EXISTS idx_election_status_closes ON election (status, closes_at);
CREATE INDEX IF NOT EXISTS idx_consensus_status_closes ON systemic_consensus (status, closes_at);

CREATE TABLE IF NOT EXISTS notice_delivery (
    id UUID NOT NULL PRIMARY KEY,
    kind VARCHAR(20) NOT NULL,
    decision_kind VARCHAR(9) NULL,
    ref_id UUID NOT NULL,
    ref_slot VARCHAR(40) NOT NULL,
    member_id UUID NULL,
    event_registration_id UUID NULL,
    recipient_key VARCHAR(48) NOT NULL,
    status VARCHAR(11) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP NULL,
    claimed_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL,
    finished_at TIMESTAMP NULL,
    error_class VARCHAR(24) NULL,
    CONSTRAINT fk_notice_delivery_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT fk_notice_delivery_registration FOREIGN KEY (event_registration_id) REFERENCES event_registration (id),
    CONSTRAINT uq_notice_delivery UNIQUE (kind, ref_id, ref_slot, recipient_key),
    CONSTRAINT chk_notice_delivery_kind CHECK (kind IN ('DECISION_OPENED', 'DECISION_REMINDER', 'MEETING_REMINDER', 'EVENT_REMINDER', 'SHIFT_REMINDER')),
    CONSTRAINT chk_notice_delivery_decision_kind CHECK (decision_kind IS NULL OR decision_kind IN ('VOTE', 'ELECTION', 'CONSENSUS')),
    CONSTRAINT chk_notice_delivery_status CHECK (status IN ('PENDING', 'ACCEPTED', 'SKIPPED', 'FAILED', 'INTERRUPTED', 'CANCELLED', 'RESTORED')),
    CONSTRAINT chk_notice_delivery_recipient CHECK (member_id IS NOT NULL OR event_registration_id IS NOT NULL)
);
CREATE INDEX IF NOT EXISTS idx_notice_delivery_due ON notice_delivery (status, next_attempt_at);
CREATE INDEX IF NOT EXISTS idx_notice_delivery_member ON notice_delivery (member_id);
CREATE INDEX IF NOT EXISTS idx_notice_delivery_registration ON notice_delivery (event_registration_id);

CREATE TABLE IF NOT EXISTS member_notification_setting (
    member_id UUID NOT NULL,
    category VARCHAR(12) NOT NULL,
    channel VARCHAR(5) NOT NULL,
    enabled BOOLEAN NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT pk_member_notification_setting PRIMARY KEY (member_id, category, channel),
    CONSTRAINT fk_member_notification_setting_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT chk_member_notification_category CHECK (category IN ('MESSAGES', 'DECISIONS', 'APPOINTMENTS')),
    CONSTRAINT chk_member_notification_channel CHECK (channel IN ('MAIL', 'PUSH')),
    CONSTRAINT chk_member_notification_no_message_mail CHECK (NOT (category = 'MESSAGES' AND channel = 'MAIL'))
);

CREATE TABLE IF NOT EXISTS meeting_rsvp (
    meeting_id UUID NOT NULL,
    member_id UUID NOT NULL,
    answer VARCHAR(5) NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT pk_meeting_rsvp PRIMARY KEY (meeting_id, member_id),
    CONSTRAINT fk_meeting_rsvp_meeting FOREIGN KEY (meeting_id) REFERENCES meeting (id),
    CONSTRAINT fk_meeting_rsvp_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT chk_meeting_rsvp_answer CHECK (answer IN ('YES', 'NO', 'MAYBE'))
);
CREATE INDEX IF NOT EXISTS idx_meeting_rsvp_member ON meeting_rsvp (member_id);

ALTER TABLE push_outbox ADD COLUMN IF NOT EXISTS categories SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE push_outbox ADD COLUMN IF NOT EXISTS deliver_until TIMESTAMP NULL;

ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS decision_notices_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS appointment_reminders_enabled BOOLEAN NOT NULL DEFAULT FALSE;

-- audit_log_entry: entity type DECISION (a deadline change or an automatic close of a vote, election or consensus round) and the actions
-- DEADLINE_CHANGED / AUTO_CLOSED (16 characters, so `action` is widened). The inline CHECKs of V1__baseline.sql carry H2 auto names, which
-- are dropped by name here (PostgreSQL knows them under other names, hence IF EXISTS everywhere).
ALTER TABLE audit_log_entry ALTER COLUMN action SET DATA TYPE VARCHAR(16);
ALTER TABLE audit_log_entry DROP CONSTRAINT IF EXISTS "CONSTRAINT_407";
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
                                'CHAT_GROUP', 'DECISION'));
ALTER TABLE audit_log_entry DROP CONSTRAINT IF EXISTS "CONSTRAINT_4070";
ALTER TABLE audit_log_entry DROP CONSTRAINT IF EXISTS audit_log_entry_action_check;
ALTER TABLE audit_log_entry DROP CONSTRAINT IF EXISTS chk_audit_log_entry_action;
ALTER TABLE audit_log_entry ADD CONSTRAINT chk_audit_log_entry_action
    CHECK (action IN ('CREATE', 'UPDATE', 'POST', 'VOID', 'DEADLINE_CHANGED', 'AUTO_CLOSED'));
