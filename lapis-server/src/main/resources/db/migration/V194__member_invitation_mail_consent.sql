-- V1.9.378 (consent in e-mail invitations): V1..V193 are untouched (already pushed, so none is extended in place).
-- Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL, no partial indexes, no data migration and no consent row for any
-- existing member.
--   * member_invitation_mail_consent: the append-only ledger of consents (a revocation only fills revoked_*). active_member_id is the nullable
--     UNIQUE slot standing in for a partial index: at most one active consent per member. "granted_on not in the future" is checked by the
--     application only (a CHECK with CURRENT_DATE is not deterministic, a restore would fail on it).
--   * organization_settings: consent_required (default TRUE) and consent_online_accepted (default FALSE), written only by InvitationConsentSwitch.
--   * meeting_invitation_delivery: status SKIPPED_NO_CONSENT (18 chars, fits VARCHAR(18)) plus consent_gap VARCHAR(20) ('ONLINE_NOT_ACCEPTED' is 19).
--   * meeting_invitation_dispatch: consent_required snapshot (historic dispatches stay FALSE).
--   * audit_log_entry.entity_type: V191's list copied verbatim plus MEMBER_INVITATION_CONSENT.
CREATE TABLE IF NOT EXISTS member_invitation_mail_consent (
    id UUID NOT NULL PRIMARY KEY,
    member_id UUID NOT NULL,
    address VARCHAR(254) NOT NULL,
    evidence VARCHAR(16) NOT NULL,
    granted_on DATE NOT NULL,
    reference VARCHAR(80) NULL,
    recorded_at TIMESTAMP NOT NULL,
    recorded_by UUID NOT NULL,
    revoked_at TIMESTAMP NULL,
    revoked_by UUID NULL,
    revocation_evidence VARCHAR(16) NULL,
    active_member_id UUID NULL,
    CONSTRAINT fk_mimc_member FOREIGN KEY (member_id) REFERENCES member (id),
    CONSTRAINT fk_mimc_recorded_by FOREIGN KEY (recorded_by) REFERENCES member (id),
    CONSTRAINT fk_mimc_revoked_by FOREIGN KEY (revoked_by) REFERENCES member (id),
    CONSTRAINT chk_mimc_evidence CHECK (evidence IN ('SELF_ONLINE', 'WRITTEN_ON_FILE')),
    CONSTRAINT chk_mimc_revocation_evidence CHECK (revocation_evidence IS NULL OR revocation_evidence IN ('SELF_ONLINE', 'WRITTEN_ON_FILE')),
    CONSTRAINT chk_mimc_revoked_all_or_none CHECK ((revoked_at IS NULL AND revoked_by IS NULL AND revocation_evidence IS NULL)
        OR (revoked_at IS NOT NULL AND revoked_by IS NOT NULL AND revocation_evidence IS NOT NULL)),
    CONSTRAINT chk_mimc_active_slot CHECK ((revoked_at IS NULL AND active_member_id IS NOT NULL AND active_member_id = member_id)
        OR (revoked_at IS NOT NULL AND active_member_id IS NULL)),
    CONSTRAINT chk_mimc_reference CHECK (reference IS NULL OR evidence = 'WRITTEN_ON_FILE'),
    CONSTRAINT chk_mimc_self_online CHECK (evidence <> 'SELF_ONLINE' OR recorded_by = member_id),
    CONSTRAINT uq_mimc_active_member UNIQUE (active_member_id)
);
CREATE INDEX IF NOT EXISTS idx_mimc_member ON member_invitation_mail_consent (member_id);
CREATE INDEX IF NOT EXISTS idx_mimc_recorded_by ON member_invitation_mail_consent (recorded_by);
CREATE INDEX IF NOT EXISTS idx_mimc_revoked_by ON member_invitation_mail_consent (revoked_by);
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS meeting_invitation_consent_required BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS meeting_invitation_consent_online_accepted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE meeting_invitation_delivery ADD COLUMN IF NOT EXISTS consent_gap VARCHAR(20) NULL;
ALTER TABLE meeting_invitation_delivery DROP CONSTRAINT IF EXISTS chk_mide_status;
ALTER TABLE meeting_invitation_delivery ADD CONSTRAINT chk_mide_status
    CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED_NO_ADDRESS', 'SKIPPED_INELIGIBLE', 'INTERRUPTED', 'CANCELLED',
                      'SKIPPED_NO_CONSENT'));
ALTER TABLE meeting_invitation_delivery DROP CONSTRAINT IF EXISTS chk_mide_consent_gap;
ALTER TABLE meeting_invitation_delivery ADD CONSTRAINT chk_mide_consent_gap
    CHECK (consent_gap IS NULL OR consent_gap IN ('NONE', 'REVOKED', 'ADDRESS_CHANGED', 'ONLINE_NOT_ACCEPTED'));
ALTER TABLE meeting_invitation_delivery DROP CONSTRAINT IF EXISTS chk_mide_consent_gap_status;
ALTER TABLE meeting_invitation_delivery ADD CONSTRAINT chk_mide_consent_gap_status
    CHECK ((status = 'SKIPPED_NO_CONSENT') = (consent_gap IS NOT NULL));
ALTER TABLE meeting_invitation_dispatch ADD COLUMN IF NOT EXISTS consent_required BOOLEAN NOT NULL DEFAULT FALSE;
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
                                'MEMBER_INVITATION_CONSENT'));
