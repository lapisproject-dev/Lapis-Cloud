-- V1.9.372 (meeting series, server): recurring ordinary Sitzungen of a committee. V1..V188 are untouched (V188 is released with 0.60.0).
-- Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL.
--   * meeting_series: the rule BODY (rrule WITHOUT COUNT/UNTIL, the end is ends_on), the phase anchor dtstart (wall clock of the instance zone),
--     lead/notice/reminder days, defaults for the generated Sitzungen. At most one non-ENDED series per (committee, kind) is checked in code under
--     the lock of the committee row (H2 has no partial index).
--   * meeting_series_template_item: the agenda items every generated Sitzung starts with (replaced as a whole list).
--   * meeting: series_id/series_slot (UNIQUE: one Sitzung per slot), previous_meeting_id (NO foreign key: a meeting -> meeting cycle the backup
--     cannot restore, like V127/V130), trigger, notice_deadline, the invitation record (who confirmed when, channel, day of dispatch), reminder mark.
--   * organization_settings.meeting_series_enabled: instance switch (default FALSE), written only by MeetingSeriesSwitch.
--   * audit_log_entry.entity_type: V181's list copied verbatim plus MEETING and MEETING_SERIES (both fit VARCHAR(29)).
CREATE TABLE IF NOT EXISTS meeting_series (
    id UUID NOT NULL PRIMARY KEY,
    committee_id UUID NOT NULL,
    kind VARCHAR(8) NOT NULL,
    title_template VARCHAR(280) NOT NULL,
    rrule VARCHAR(255) NOT NULL,
    dtstart TIMESTAMP NOT NULL,
    ends_on DATE NULL,
    lead_days INT NOT NULL,
    notice_days INT NULL,
    reminder_days INT NOT NULL DEFAULT 3,
    default_location VARCHAR(300) NULL,
    default_format VARCHAR(9) NOT NULL,
    default_chair_member_id UUID NULL,
    default_minute_taker_member_id UUID NULL,
    status VARCHAR(8) NOT NULL,
    created_by UUID NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_meeting_series_committee FOREIGN KEY (committee_id) REFERENCES committee (id),
    CONSTRAINT fk_meeting_series_chair FOREIGN KEY (default_chair_member_id) REFERENCES member (id),
    CONSTRAINT fk_meeting_series_minute_taker FOREIGN KEY (default_minute_taker_member_id) REFERENCES member (id),
    CONSTRAINT fk_meeting_series_created_by FOREIGN KEY (created_by) REFERENCES member (id),
    CONSTRAINT chk_meeting_series_kind CHECK (kind IN ('ORDINARY')),
    CONSTRAINT chk_meeting_series_status CHECK (status IN ('ACTIVE', 'PAUSED', 'ENDED')),
    CONSTRAINT chk_meeting_series_format CHECK (default_format IN ('IN_PERSON', 'ONLINE', 'HYBRID')),
    CONSTRAINT chk_meeting_series_lead_days CHECK (lead_days BETWEEN 1 AND 180),
    CONSTRAINT chk_meeting_series_notice_days CHECK (notice_days IS NULL OR notice_days BETWEEN 0 AND 90),
    CONSTRAINT chk_meeting_series_reminder_days CHECK (reminder_days BETWEEN 0 AND 90)
);
CREATE INDEX IF NOT EXISTS idx_meeting_series_committee ON meeting_series (committee_id);
CREATE TABLE IF NOT EXISTS meeting_series_template_item (
    id UUID NOT NULL PRIMARY KEY,
    series_id UUID NOT NULL,
    position INT NOT NULL,
    title VARCHAR(300) NOT NULL,
    description VARCHAR(4000) NULL,
    CONSTRAINT fk_meeting_series_template_series FOREIGN KEY (series_id) REFERENCES meeting_series (id),
    CONSTRAINT chk_meeting_series_template_position CHECK (position BETWEEN 1 AND 30),
    CONSTRAINT uq_meeting_series_template_position UNIQUE (series_id, position)
);
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS series_id UUID NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS series_slot TIMESTAMP NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS previous_meeting_id UUID NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS trigger VARCHAR(24) NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS notice_deadline DATE NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS invitation_reminder_sent_at TIMESTAMP NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS invitation_confirmed_at TIMESTAMP NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS invitation_confirmed_by UUID NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS invitation_channel VARCHAR(10) NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS invitation_sent_on DATE NULL;
UPDATE meeting SET trigger = 'MANUAL' WHERE trigger IS NULL;
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS fk_meeting_series;
ALTER TABLE meeting ADD CONSTRAINT fk_meeting_series FOREIGN KEY (series_id) REFERENCES meeting_series (id);
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS fk_meeting_invitation_confirmed_by;
ALTER TABLE meeting ADD CONSTRAINT fk_meeting_invitation_confirmed_by FOREIGN KEY (invitation_confirmed_by) REFERENCES member (id);
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_trigger;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_trigger CHECK (trigger IS NULL OR trigger IN ('MANUAL', 'TURNUS'));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_invitation_channel;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_invitation_channel
    CHECK (invitation_channel IS NULL OR invitation_channel IN ('PDF', 'POST', 'EMAIL', 'OTHER'));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_series_slot;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_series_slot CHECK ((series_id IS NULL) = (series_slot IS NULL));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_invitation_confirmed;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_invitation_confirmed
    CHECK ((invitation_confirmed_at IS NULL) = (invitation_confirmed_by IS NULL));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS uq_meeting_series_slot;
ALTER TABLE meeting ADD CONSTRAINT uq_meeting_series_slot UNIQUE (series_id, series_slot);
CREATE INDEX IF NOT EXISTS idx_meeting_series ON meeting (series_id);
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS meeting_series_enabled BOOLEAN NOT NULL DEFAULT FALSE;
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
                                'MEETING', 'MEETING_SERIES'));
