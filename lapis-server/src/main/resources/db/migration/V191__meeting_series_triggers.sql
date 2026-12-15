-- V1.9.375 (meeting series, wave 3: triggers): V1..V190 are untouched (V190 is already pushed, so it is NOT extended in place).
-- Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL, no partial indexes (nullable UNIQUE slot columns stand in for them).
--   * meeting: trigger gains NEXT_MEETING_DECISION, POSTPONEMENT, QUORUM_FAILED, REPLACEMENT, MINORITY_REQUEST; replaces_meeting_id /
--     trigger_source_id (NO foreign keys: meeting -> meeting is a cycle the backup cannot restore) are UNIQUE so a lost race is a unique violation;
--     quorum_relief (+ confirmation time) for a repeat Sitzung after a failed quorum. CHECKs are written as OR pairs because trigger is nullable.
--   * agenda_item: kind (REGULAR, NEXT_MEETING, ELECTION_PREP) and the outcome of a next-meeting decision.
--   * meeting_series: minority quorum / deadline, term election lead, quorum relief switch (no defaults: the statute decides).
--   * meeting_minority_request / meeting_minority_support / meeting_series_term_notice: new tables.
--   * meeting_invitation_dispatch.snapshot_quorum_relief: the quorum sentence is part of the frozen snapshot.
--   * audit_log_entry.entity_type: V190's list copied verbatim plus MEETING_MINORITY_REQUEST (24 chars, the column is VARCHAR(29)).
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS replaces_meeting_id UUID NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS trigger_source_id UUID NULL;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS quorum_relief BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE meeting ADD COLUMN IF NOT EXISTS quorum_relief_notice_confirmed_at TIMESTAMP NULL;
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_trigger;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_trigger
    CHECK (trigger IS NULL OR trigger IN ('MANUAL', 'TURNUS', 'NEXT_MEETING_DECISION', 'POSTPONEMENT', 'QUORUM_FAILED', 'REPLACEMENT',
                                          'MINORITY_REQUEST'));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS uq_meeting_replaces;
ALTER TABLE meeting ADD CONSTRAINT uq_meeting_replaces UNIQUE (replaces_meeting_id);
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS uq_meeting_trigger_source;
ALTER TABLE meeting ADD CONSTRAINT uq_meeting_trigger_source UNIQUE (trigger_source_id);
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_replaces;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_replaces
    CHECK ((replaces_meeting_id IS NULL AND (trigger IS NULL OR trigger NOT IN ('POSTPONEMENT', 'QUORUM_FAILED', 'REPLACEMENT')))
           OR (replaces_meeting_id IS NOT NULL AND trigger IS NOT NULL AND trigger IN ('POSTPONEMENT', 'QUORUM_FAILED', 'REPLACEMENT')));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_trigger_source;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_trigger_source
    CHECK ((trigger_source_id IS NULL AND (trigger IS NULL OR trigger NOT IN ('NEXT_MEETING_DECISION', 'MINORITY_REQUEST')))
           OR (trigger_source_id IS NOT NULL AND trigger IS NOT NULL AND trigger IN ('NEXT_MEETING_DECISION', 'MINORITY_REQUEST')));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_quorum_relief;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_quorum_relief CHECK (quorum_relief = FALSE OR (trigger IS NOT NULL AND trigger = 'QUORUM_FAILED'));
ALTER TABLE meeting DROP CONSTRAINT IF EXISTS chk_meeting_relief_notice;
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_relief_notice
    CHECK (quorum_relief_notice_confirmed_at IS NULL OR quorum_relief = TRUE);

ALTER TABLE agenda_item ADD COLUMN IF NOT EXISTS kind VARCHAR(16) NOT NULL DEFAULT 'REGULAR';
ALTER TABLE agenda_item ADD COLUMN IF NOT EXISTS next_meeting_at TIMESTAMP NULL;
ALTER TABLE agenda_item ADD COLUMN IF NOT EXISTS next_meeting_outcome VARCHAR(16) NULL;
ALTER TABLE agenda_item ADD COLUMN IF NOT EXISTS next_meeting_result_id UUID NULL;
ALTER TABLE agenda_item DROP CONSTRAINT IF EXISTS chk_agenda_item_kind;
ALTER TABLE agenda_item ADD CONSTRAINT chk_agenda_item_kind CHECK (kind IN ('REGULAR', 'NEXT_MEETING', 'ELECTION_PREP'));
ALTER TABLE agenda_item DROP CONSTRAINT IF EXISTS chk_agenda_item_next_outcome;
ALTER TABLE agenda_item ADD CONSTRAINT chk_agenda_item_next_outcome
    CHECK (next_meeting_outcome IS NULL OR next_meeting_outcome IN ('CREATED', 'MOVED', 'SKIPPED_INVITED'));
ALTER TABLE agenda_item DROP CONSTRAINT IF EXISTS chk_agenda_item_next_fields;
ALTER TABLE agenda_item ADD CONSTRAINT chk_agenda_item_next_fields
    CHECK (kind = 'NEXT_MEETING' OR (next_meeting_at IS NULL AND next_meeting_outcome IS NULL AND next_meeting_result_id IS NULL));
ALTER TABLE agenda_item DROP CONSTRAINT IF EXISTS chk_agenda_item_next_at;
ALTER TABLE agenda_item ADD CONSTRAINT chk_agenda_item_next_at CHECK (kind <> 'NEXT_MEETING' OR next_meeting_at IS NOT NULL);

ALTER TABLE meeting_series ADD COLUMN IF NOT EXISTS minority_quorum_percent INT NULL;
ALTER TABLE meeting_series ADD COLUMN IF NOT EXISTS minority_deadline_days INT NULL;
ALTER TABLE meeting_series ADD COLUMN IF NOT EXISTS term_election_lead_days INT NULL;
ALTER TABLE meeting_series ADD COLUMN IF NOT EXISTS quorum_relief_on_repeat BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE meeting_series DROP CONSTRAINT IF EXISTS chk_meeting_series_minority_percent;
ALTER TABLE meeting_series ADD CONSTRAINT chk_meeting_series_minority_percent
    CHECK (minority_quorum_percent IS NULL OR minority_quorum_percent BETWEEN 1 AND 100);
ALTER TABLE meeting_series DROP CONSTRAINT IF EXISTS chk_meeting_series_minority_days;
ALTER TABLE meeting_series ADD CONSTRAINT chk_meeting_series_minority_days
    CHECK (minority_deadline_days IS NULL OR minority_deadline_days BETWEEN 1 AND 180);
ALTER TABLE meeting_series DROP CONSTRAINT IF EXISTS chk_meeting_series_minority_pair;
ALTER TABLE meeting_series ADD CONSTRAINT chk_meeting_series_minority_pair
    CHECK ((minority_quorum_percent IS NULL AND minority_deadline_days IS NULL)
           OR (minority_quorum_percent IS NOT NULL AND minority_deadline_days IS NOT NULL));
ALTER TABLE meeting_series DROP CONSTRAINT IF EXISTS chk_meeting_series_term_lead;
ALTER TABLE meeting_series ADD CONSTRAINT chk_meeting_series_term_lead
    CHECK (term_election_lead_days IS NULL OR term_election_lead_days BETWEEN 7 AND 365);

CREATE TABLE IF NOT EXISTS meeting_minority_request (
    id UUID NOT NULL PRIMARY KEY,
    committee_id UUID NOT NULL,
    series_id UUID NOT NULL,
    title VARCHAR(300) NOT NULL,
    reason VARCHAR(2000) NULL,
    status VARCHAR(10) NOT NULL,
    open_slot VARCHAR(80) NULL,
    required_count INT NOT NULL,
    electorate_count INT NOT NULL,
    created_by UUID NULL,
    created_at TIMESTAMP NOT NULL,
    expires_on DATE NOT NULL,
    reached_at TIMESTAMP NULL,
    convene_deadline DATE NULL,
    reminder_sent_at TIMESTAMP NULL,
    fulfilled_meeting_id UUID NULL,
    CONSTRAINT fk_mmr_committee FOREIGN KEY (committee_id) REFERENCES committee (id),
    CONSTRAINT fk_mmr_series FOREIGN KEY (series_id) REFERENCES meeting_series (id),
    CONSTRAINT fk_mmr_created_by FOREIGN KEY (created_by) REFERENCES member (id),
    CONSTRAINT chk_mmr_status CHECK (status IN ('OPEN', 'REACHED', 'FULFILLED', 'EXPIRED', 'WITHDRAWN')),
    CONSTRAINT chk_mmr_required CHECK (required_count >= 1),
    CONSTRAINT chk_mmr_reached CHECK ((status IN ('REACHED', 'FULFILLED') AND reached_at IS NOT NULL)
                                      OR (status NOT IN ('REACHED', 'FULFILLED'))),
    CONSTRAINT chk_mmr_fulfilled CHECK ((status = 'FULFILLED' AND fulfilled_meeting_id IS NOT NULL)
                                        OR (status <> 'FULFILLED' AND fulfilled_meeting_id IS NULL)),
    CONSTRAINT chk_mmr_open_slot CHECK ((status = 'OPEN' AND open_slot IS NOT NULL) OR (status <> 'OPEN' AND open_slot IS NULL)),
    CONSTRAINT uq_mmr_open_slot UNIQUE (open_slot)
);
CREATE INDEX IF NOT EXISTS idx_mmr_committee_status ON meeting_minority_request (committee_id, status);
CREATE TABLE IF NOT EXISTS meeting_minority_support (
    id UUID NOT NULL PRIMARY KEY,
    request_id UUID NOT NULL,
    member_id UUID NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_mms_request FOREIGN KEY (request_id) REFERENCES meeting_minority_request (id),
    CONSTRAINT fk_mms_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT uq_mms_request_member UNIQUE (request_id, member_id)
);
CREATE TABLE IF NOT EXISTS meeting_series_term_notice (
    id UUID NOT NULL PRIMARY KEY,
    series_id UUID NOT NULL,
    term_end DATE NOT NULL,
    agenda_item_id UUID NULL,
    reminder_sent_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT fk_mstn_series FOREIGN KEY (series_id) REFERENCES meeting_series (id),
    CONSTRAINT uq_mstn_series_term UNIQUE (series_id, term_end)
);

ALTER TABLE meeting_invitation_dispatch ADD COLUMN IF NOT EXISTS snapshot_quorum_relief BOOLEAN NOT NULL DEFAULT FALSE;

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
                                'MEETING', 'MEETING_SERIES', 'MEETING_INVITATION', 'MEETING_MINORITY_REQUEST'));
