-- V1.9.402 -- voting proxy (Stimmrechtsübertragung, audit wave 14, F05). Additive only: new columns have a default or are NULL, no row
-- is updated, so existing rows satisfy every new CHECK. Runs on H2 (MODE=PostgreSQL) and PostgreSQL. Whether a proxy is admissible depends
-- on the statutes and the law; the schema only records what was declared.

ALTER TABLE committee ADD COLUMN proxy_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE committee ADD COLUMN proxy_max_per_holder INTEGER NOT NULL DEFAULT 1;
ALTER TABLE committee ADD COLUMN proxy_admission VARCHAR(12) NOT NULL DEFAULT 'PER_MEETING';
ALTER TABLE committee ADD CONSTRAINT chk_committee_proxy_max CHECK (proxy_max_per_holder BETWEEN 1 AND 10);
ALTER TABLE committee ADD CONSTRAINT chk_committee_proxy_admission CHECK (proxy_admission IN ('PER_MEETING', 'ALL_MEETINGS'));

ALTER TABLE meeting ADD COLUMN proxy_admission_decision VARCHAR(12) NULL;
ALTER TABLE meeting ADD COLUMN proxy_admission_max INTEGER NULL;
-- No foreign key: resolution.meeting_id already points to meeting, a second one would close a cycle the backup cannot restore.
ALTER TABLE meeting ADD COLUMN proxy_admission_resolution_id UUID NULL;
ALTER TABLE meeting ADD COLUMN proxy_admission_without_resolution BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE meeting ADD COLUMN proxy_admission_decided_at TIMESTAMP NULL;
ALTER TABLE meeting ADD COLUMN proxy_admission_decided_by UUID NULL REFERENCES member (id);
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_proxy_decision
    CHECK (proxy_admission_decision IS NULL OR proxy_admission_decision IN ('ADMITTED', 'NOT_ADMITTED'));
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_proxy_max CHECK (proxy_admission_max IS NULL OR proxy_admission_max BETWEEN 1 AND 10);
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_proxy_admitted
    CHECK (proxy_admission_decision IS NULL OR proxy_admission_decision <> 'ADMITTED'
        OR (proxy_admission_resolution_id IS NOT NULL AND proxy_admission_max IS NOT NULL));
ALTER TABLE meeting ADD CONSTRAINT chk_meeting_proxy_not_admitted
    CHECK (proxy_admission_decision IS NULL OR proxy_admission_decision <> 'NOT_ADMITTED'
        OR (proxy_admission_resolution_id IS NOT NULL AND proxy_admission_without_resolution = FALSE)
        OR (proxy_admission_resolution_id IS NULL AND proxy_admission_without_resolution = TRUE));

CREATE TABLE voting_proxy (
    id UUID NOT NULL PRIMARY KEY,
    meeting_id UUID NOT NULL REFERENCES meeting (id),
    grantor_member_id UUID NOT NULL REFERENCES member (id),
    holder_member_id UUID NOT NULL REFERENCES member (id),
    status VARCHAR(12) NOT NULL,
    status_reason VARCHAR(32) NULL,
    channel VARCHAR(6) NOT NULL,
    declared_at TIMESTAMP NOT NULL,
    paper_presented_at TIMESTAMP NULL,
    recorded_by UUID NULL REFERENCES member (id),
    status_changed_at TIMESTAMP NOT NULL,
    status_changed_by UUID NULL REFERENCES member (id),
    -- H2 has no partial unique index: the grantor id while the proxy is WAITING or ACTIVE, NULL otherwise.
    open_grantor_key UUID NULL,
    CONSTRAINT chk_voting_proxy_status CHECK (status IN ('WAITING', 'ACTIVE', 'NOT_ADMITTED', 'REVOKED', 'ENDED')),
    CONSTRAINT chk_voting_proxy_reason CHECK (status_reason IS NULL OR status_reason IN ('MAX_LOWERED', 'NOT_ADMITTED_BY_BODY',
        'NO_DECISION_BEFORE_FIRST_VOTE', 'MEETING_CANCELLED', 'MEETING_CLOSED', 'REVOKED_BY_GRANTOR', 'REVOKED_BY_RECORDER')),
    CONSTRAINT chk_voting_proxy_channel CHECK (channel IN ('PORTAL', 'PAPER')),
    CONSTRAINT chk_voting_proxy_self CHECK (grantor_member_id <> holder_member_id),
    CONSTRAINT chk_voting_proxy_paper CHECK ((channel = 'PAPER' AND paper_presented_at IS NOT NULL AND recorded_by IS NOT NULL)
        OR (channel = 'PORTAL' AND paper_presented_at IS NULL AND recorded_by IS NULL)),
    CONSTRAINT chk_voting_proxy_open_key CHECK ((status IN ('WAITING', 'ACTIVE') AND open_grantor_key IS NOT NULL)
        OR (status NOT IN ('WAITING', 'ACTIVE') AND open_grantor_key IS NULL)),
    CONSTRAINT chk_voting_proxy_open_key_value CHECK (open_grantor_key IS NULL OR open_grantor_key = grantor_member_id)
);
CREATE UNIQUE INDEX uq_voting_proxy_open_grantor ON voting_proxy (meeting_id, open_grantor_key);
CREATE INDEX idx_voting_proxy_meeting ON voting_proxy (meeting_id);
CREATE INDEX idx_voting_proxy_holder ON voting_proxy (meeting_id, holder_member_id);
CREATE INDEX idx_voting_proxy_grantor ON voting_proxy (grantor_member_id);

-- Who cast a carried ballot. Only for named (open) ballots: a secret ballot has no member_id and therefore can never carry a holder.
ALTER TABLE election_ballot ADD COLUMN cast_by_member_id UUID NULL REFERENCES member (id);
ALTER TABLE election_ballot ADD CONSTRAINT chk_election_ballot_cast_by
    CHECK (cast_by_member_id IS NULL OR (member_id IS NOT NULL AND cast_by_member_id <> member_id));

ALTER TABLE resolution ADD COLUMN proxy_vote_count INTEGER NULL;
ALTER TABLE resolution ADD CONSTRAINT chk_resolution_proxy_votes CHECK (proxy_vote_count IS NULL OR proxy_vote_count >= 0);

-- Audit entity types: the V206 list repeated, VOTING_PROXY appended. V206 is left untouched: it may already have run somewhere.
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
                                'VOTING_PROXY'));
