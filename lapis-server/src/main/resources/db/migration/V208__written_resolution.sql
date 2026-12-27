-- V1.9.402 -- written resolution (Umlaufbeschluss, audit wave 14, F05). Additive: two committee columns with defaults, three new tables,
-- resolution.meeting_id becomes nullable (every existing row keeps its meeting). Whether this procedure is admissible depends on the
-- statutes and the law; the schema only records it.

ALTER TABLE committee ADD COLUMN written_resolution_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE committee ADD COLUMN written_resolution_default_rule VARCHAR(18) NOT NULL DEFAULT 'UNANIMOUS_CONSENT';
ALTER TABLE committee ADD COLUMN written_resolution_default_majority VARCHAR(14) NULL;
ALTER TABLE committee ADD CONSTRAINT chk_committee_wr_rule CHECK (written_resolution_default_rule IN ('UNANIMOUS_CONSENT', 'ALL_VOTE_MAJORITY'));
ALTER TABLE committee ADD CONSTRAINT chk_committee_wr_majority CHECK (written_resolution_default_majority IS NULL
    OR written_resolution_default_majority IN ('SIMPLE', 'TWO_THIRDS', 'THREE_QUARTERS'));
ALTER TABLE committee ADD CONSTRAINT chk_committee_wr_pair
    CHECK ((written_resolution_default_rule = 'ALL_VOTE_MAJORITY' AND written_resolution_default_majority IS NOT NULL)
        OR (written_resolution_default_rule = 'UNANIMOUS_CONSENT' AND written_resolution_default_majority IS NULL));

CREATE TABLE written_resolution (
    id UUID NOT NULL PRIMARY KEY,
    committee_id UUID NOT NULL REFERENCES committee (id),
    title VARCHAR(300) NOT NULL,
    text VARCHAR(4000) NOT NULL,
    rule VARCHAR(18) NOT NULL,
    majority VARCHAR(14) NULL,
    status VARCHAR(12) NOT NULL,
    not_reached_reason VARCHAR(24) NULL,
    started_by UUID NOT NULL REFERENCES member (id),
    started_at TIMESTAMP NOT NULL,
    closes_at TIMESTAMP NOT NULL,
    electorate_frozen_at TIMESTAMP NOT NULL,
    electorate_count INTEGER NOT NULL,
    decided_at TIMESTAMP NULL,
    votes_yes INTEGER NULL,
    votes_no INTEGER NULL,
    votes_abstain INTEGER NULL,
    votes_missing INTEGER NULL,
    -- No foreign key: resolution.written_resolution_id already points here, a second one would close a cycle the backup cannot restore.
    resolution_id UUID NULL,
    CONSTRAINT chk_wr_rule CHECK (rule IN ('UNANIMOUS_CONSENT', 'ALL_VOTE_MAJORITY')),
    CONSTRAINT chk_wr_majority CHECK (majority IS NULL OR majority IN ('SIMPLE', 'TWO_THIRDS', 'THREE_QUARTERS')),
    CONSTRAINT chk_wr_pair CHECK ((rule = 'ALL_VOTE_MAJORITY' AND majority IS NOT NULL) OR (rule = 'UNANIMOUS_CONSENT' AND majority IS NULL)),
    CONSTRAINT chk_wr_status CHECK (status IN ('OPEN', 'ADOPTED', 'REJECTED', 'NOT_REACHED')),
    CONSTRAINT chk_wr_reason CHECK (not_reached_reason IS NULL OR not_reached_reason IN ('REFUSED', 'DEADLINE_MISSING_VOTES', 'ELECTORATE_CHANGED')),
    CONSTRAINT chk_wr_decided CHECK ((status = 'OPEN' AND decided_at IS NULL) OR (status <> 'OPEN' AND decided_at IS NOT NULL)),
    CONSTRAINT chk_wr_not_reached CHECK ((status = 'NOT_REACHED' AND not_reached_reason IS NOT NULL)
        OR (status <> 'NOT_REACHED' AND not_reached_reason IS NULL)),
    CONSTRAINT chk_wr_resolution CHECK (status NOT IN ('ADOPTED', 'REJECTED') OR resolution_id IS NOT NULL)
);
CREATE INDEX idx_written_resolution_committee ON written_resolution (committee_id);
CREATE INDEX idx_written_resolution_open ON written_resolution (status, closes_at);

CREATE TABLE written_resolution_eligible_voter (
    id UUID NOT NULL PRIMARY KEY,
    written_resolution_id UUID NOT NULL REFERENCES written_resolution (id),
    member_id UUID NOT NULL REFERENCES member (id),
    CONSTRAINT uq_wr_eligible UNIQUE (written_resolution_id, member_id)
);

CREATE TABLE written_resolution_ballot (
    id UUID NOT NULL PRIMARY KEY,
    written_resolution_id UUID NOT NULL REFERENCES written_resolution (id),
    member_id UUID NOT NULL REFERENCES member (id),
    answer VARCHAR(7) NOT NULL,
    cast_at TIMESTAMP NOT NULL,
    CONSTRAINT chk_wr_answer CHECK (answer IN ('YES', 'NO', 'ABSTAIN')),
    CONSTRAINT uq_wr_ballot UNIQUE (written_resolution_id, member_id)
);

ALTER TABLE resolution ALTER COLUMN meeting_id DROP NOT NULL;
ALTER TABLE resolution ADD COLUMN written_resolution_id UUID NULL REFERENCES written_resolution (id);
ALTER TABLE resolution ADD CONSTRAINT chk_resolution_origin
    CHECK ((meeting_id IS NOT NULL AND written_resolution_id IS NULL) OR (meeting_id IS NULL AND written_resolution_id IS NOT NULL));
CREATE UNIQUE INDEX uq_resolution_written ON resolution (written_resolution_id);

-- The inline CHECK of V1 has no name: "CONSTRAINT_A0A1" on H2 (measured on a schema migrated to V206; deterministic because V1 is fixed),
-- resolution_resolution_mode_check on PostgreSQL. Both are dropped, then the one named CHECK is added.
ALTER TABLE resolution DROP CONSTRAINT IF EXISTS "CONSTRAINT_A0A1";
ALTER TABLE resolution DROP CONSTRAINT IF EXISTS resolution_resolution_mode_check;
ALTER TABLE resolution DROP CONSTRAINT IF EXISTS chk_resolution_mode;
ALTER TABLE resolution ADD CONSTRAINT chk_resolution_mode
    CHECK (resolution_mode IN ('COMMITTEE_QUORUM', 'MERITOCRATIC', 'DEMOCRATIC', 'SYSTEMIC_CONSENSUS', 'WRITTEN_RESOLUTION'));

-- Audit entity types: the V207 list repeated, WRITTEN_RESOLUTION appended.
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
                                'COLLECTIVE_RECEIPT_RUN', 'COLLECTIVE_RECEIPT', 'CERTIFIED_REVERSAL_REJECTION',
                                'MEMBER_IMPORT', 'MEMBER_EXPORT',
                                'VOTING_PROXY', 'WRITTEN_RESOLUTION'));
