-- V1.9.399 (audit F06): closing a fiscal (calendar) year. organization_settings.fiscal_locked_through is written only by the close
-- workflow. fiscal_year_close holds one row per year (so there is at most one open request per year), fiscal_year_close_event the history.
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS fiscal_locked_through DATE NULL;

CREATE TABLE IF NOT EXISTS fiscal_year_close (
    id                     UUID          NOT NULL PRIMARY KEY,
    fiscal_year            INTEGER       NOT NULL,
    state                  VARCHAR(16)   NOT NULL,
    requested_by           UUID          NULL REFERENCES member (id),
    requested_at           TIMESTAMP     NULL,
    request_note           VARCHAR(1000) NULL,
    requested_posted_count INTEGER       NULL,
    requested_draft_count  INTEGER       NULL,
    confirmed_by           UUID          NULL REFERENCES member (id),
    confirmed_at           TIMESTAMP     NULL,
    reopened_by            UUID          NULL REFERENCES member (id),
    reopened_at            TIMESTAMP     NULL,
    reopen_reason          VARCHAR(1000) NULL,
    version                INTEGER       NOT NULL,
    CONSTRAINT uq_fiscal_year_close_year UNIQUE (fiscal_year),
    CONSTRAINT chk_fiscal_year_close_state CHECK (state IN ('OPEN', 'CLOSE_REQUESTED', 'CLOSED', 'REOPENED')),
    CONSTRAINT chk_fiscal_year_close_year CHECK (fiscal_year BETWEEN 1900 AND 9999)
);

CREATE TABLE IF NOT EXISTS fiscal_year_close_event (
    id              UUID          NOT NULL PRIMARY KEY,
    fiscal_year     INTEGER       NOT NULL,
    event           VARCHAR(16)   NOT NULL,
    actor_member_id UUID          NULL REFERENCES member (id),
    actor_role      VARCHAR(16)   NULL,
    occurred_at     TIMESTAMP     NOT NULL,
    note            VARCHAR(1000) NULL,
    posted_count    INTEGER       NULL,
    draft_count     INTEGER       NULL,
    CONSTRAINT chk_fiscal_year_close_event CHECK (event IN ('REQUESTED', 'WITHDRAWN', 'REJECTED', 'CONFIRMED', 'REOPENED'))
);
CREATE INDEX IF NOT EXISTS ix_fiscal_year_close_event_year ON fiscal_year_close_event (fiscal_year, occurred_at);

-- audit_log_entry: two new entity types (the V200 list verbatim, the new ones appended).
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
                                'CHAT_GROUP', 'DECISION',
                                'FISCAL_YEAR_CLOSE', 'JOURNAL_POSTING_REJECTION'));
