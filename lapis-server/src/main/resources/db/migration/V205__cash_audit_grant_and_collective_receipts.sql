-- V1.9.400 (audit F07 and F08): time-limited cash audit access, the register of donation receipts and the annual collective receipts.
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS collective_receipts_enabled BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS cash_audit_grant (
    id               UUID          NOT NULL PRIMARY KEY,
    member_id        UUID          NOT NULL REFERENCES member (id),
    fiscal_year      INTEGER       NOT NULL,
    valid_from       DATE          NOT NULL,
    valid_until      DATE          NOT NULL,
    granted_by       UUID          NULL REFERENCES member (id),
    granted_at       TIMESTAMP     NOT NULL,
    revoked_by       UUID          NULL REFERENCES member (id),
    revoked_at       TIMESTAMP     NULL,
    revoke_reason    VARCHAR(200)  NULL,
    sign_off_verdict VARCHAR(16)   NULL,
    sign_off_note    VARCHAR(4000) NULL,
    signed_off_at    TIMESTAMP     NULL,
    version          INTEGER       NOT NULL,
    CONSTRAINT chk_cash_audit_grant_year CHECK (fiscal_year BETWEEN 1900 AND 9999),
    CONSTRAINT chk_cash_audit_grant_period CHECK (valid_until >= valid_from),
    CONSTRAINT chk_cash_audit_grant_verdict CHECK (sign_off_verdict IN ('NO_OBJECTION', 'OBJECTIONS')),
    CONSTRAINT chk_cash_audit_grant_signed CHECK ((sign_off_verdict IS NULL) = (signed_off_at IS NULL))
);
CREATE INDEX IF NOT EXISTS ix_cash_audit_grant_member_year ON cash_audit_grant (member_id, fiscal_year);

-- active_key is the calendar year while RUNNING and NULL afterwards (H2 has no partial index).
CREATE TABLE IF NOT EXISTS collective_receipt_run (
    id                UUID          NOT NULL PRIMARY KEY,
    calendar_year     INTEGER       NOT NULL,
    state             VARCHAR(16)   NOT NULL,
    active_key        VARCHAR(16)   NULL,
    fingerprint       VARCHAR(64)   NOT NULL,
    started_by        UUID          NULL REFERENCES member (id),
    started_at        TIMESTAMP     NOT NULL,
    finished_at       TIMESTAMP     NULL,
    donor_count       INTEGER       NOT NULL,
    entry_count       INTEGER       NOT NULL,
    issued_count      INTEGER       NOT NULL,
    skipped_count     INTEGER       NOT NULL,
    total_amount      NUMERIC(19,2) NOT NULL,
    client_request_id UUID          NULL,
    version           INTEGER       NOT NULL,
    CONSTRAINT uq_collective_receipt_run_active UNIQUE (active_key),
    CONSTRAINT uq_collective_receipt_run_request UNIQUE (client_request_id),
    CONSTRAINT chk_collective_receipt_run_state CHECK (state IN ('RUNNING', 'COMPLETED', 'ABORTED'))
);
CREATE INDEX IF NOT EXISTS ix_collective_receipt_run_year ON collective_receipt_run (calendar_year, started_at);

CREATE TABLE IF NOT EXISTS collective_receipt (
    id                     UUID          NOT NULL PRIMARY KEY,
    run_id                 UUID          NOT NULL REFERENCES collective_receipt_run (id),
    calendar_year          INTEGER       NOT NULL,
    donor_member_id        UUID          NOT NULL REFERENCES member (id),
    state                  VARCHAR(16)   NOT NULL,
    skip_reason            VARCHAR(24)   NULL,
    legacy_warning         BOOLEAN       NOT NULL DEFAULT FALSE,
    legacy_decision        VARCHAR(8)    NULL,
    document_id            UUID          NULL REFERENCES document (id),
    issued_at              TIMESTAMP     NULL,
    total_amount           NUMERIC(19,2) NOT NULL,
    entry_count            INTEGER       NOT NULL,
    mail_queued_at         TIMESTAMP     NULL,
    postal_delivery_log_id UUID          NULL REFERENCES postal_delivery_log (id),
    -- Set just before the paid letter is handed to the provider, cleared together with linking the delivery log.
    postal_dispatch_started_at TIMESTAMP NULL,
    version                INTEGER       NOT NULL,
    CONSTRAINT uq_collective_receipt_run_donor UNIQUE (run_id, donor_member_id),
    CONSTRAINT chk_collective_receipt_state CHECK (state IN ('PLANNED', 'ISSUED', 'SKIPPED', 'EXCLUDED')),
    CONSTRAINT chk_collective_receipt_skip CHECK (skip_reason IN ('CHANGED', 'NO_ADDRESS', 'NO_TAX_EXEMPTION', 'NOTHING_LEFT')),
    CONSTRAINT chk_collective_receipt_legacy CHECK (legacy_decision IN ('INCLUDE', 'EXCLUDE'))
);
CREATE INDEX IF NOT EXISTS ix_collective_receipt_donor ON collective_receipt (donor_member_id, calendar_year);
CREATE INDEX IF NOT EXISTS ix_collective_receipt_run_state ON collective_receipt (run_id, state);

-- The frozen list of donations of one receipt, written when the run starts.
CREATE TABLE IF NOT EXISTS collective_receipt_entry (
    id                    UUID          NOT NULL PRIMARY KEY,
    collective_receipt_id UUID          NOT NULL REFERENCES collective_receipt (id),
    journal_entry_id      UUID          NOT NULL REFERENCES journal_entry (id),
    entry_date            DATE          NOT NULL,
    amount                NUMERIC(19,2) NOT NULL,
    CONSTRAINT uq_collective_receipt_entry UNIQUE (collective_receipt_id, journal_entry_id),
    CONSTRAINT chk_collective_receipt_entry_amount CHECK (amount > 0)
);
CREATE INDEX IF NOT EXISTS ix_collective_receipt_entry_journal ON collective_receipt_entry (journal_entry_id);

-- One donation is certified at most once, either individually (SINGLE) or in a collective receipt.
CREATE TABLE IF NOT EXISTS donation_receipt_register (
    id                    UUID        NOT NULL PRIMARY KEY,
    journal_entry_id      UUID        NOT NULL REFERENCES journal_entry (id),
    kind                  VARCHAR(10) NOT NULL,
    collective_receipt_id UUID        NULL REFERENCES collective_receipt (id),
    issued_at             TIMESTAMP   NOT NULL,
    issued_by             UUID        NULL REFERENCES member (id),
    CONSTRAINT uq_donation_receipt_register_entry UNIQUE (journal_entry_id),
    CONSTRAINT chk_donation_receipt_register_kind CHECK (kind IN ('SINGLE', 'COLLECTIVE')),
    CONSTRAINT chk_donation_receipt_register_ref CHECK ((kind = 'COLLECTIVE') = (collective_receipt_id IS NOT NULL))
);
CREATE INDEX IF NOT EXISTS ix_donation_receipt_register_receipt ON donation_receipt_register (collective_receipt_id);

-- audit_log_entry: six new entity types (the V204 list verbatim, the new ones appended).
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
                                'FISCAL_YEAR_CLOSE', 'JOURNAL_POSTING_REJECTION',
                                'CASH_AUDIT_GRANT', 'CASH_AUDIT_CHAIN_CHECK', 'DONATION_RECEIPT',
                                'COLLECTIVE_RECEIPT_RUN', 'COLLECTIVE_RECEIPT', 'CERTIFIED_REVERSAL_REJECTION'));
