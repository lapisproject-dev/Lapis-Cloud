-- V1.9.347 (translation wave T6): just-in-time machine translation of the free text (`notes`) of a CARPOOL trip, members only.
-- V1..V180 are untouched (V180 is on the pushed master). Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL.
--   * carpool_posting.translation_consent / _by / _at: the author's consent (default FALSE). Written only by CarpoolTranslationConsent. While
--     the consent is TRUE the decider and the time are set (chk_carpool_posting_translation_consent).
--   * organization_settings.carpool_translation_enabled: separate instance switch for the carpool (default FALSE). Effective only together
--     with translation_enabled (fail closed).
--   * content_translation.content_type may now be 'CARPOOL' (7 characters), content_translation.field may now be 'NOTES' (5 characters).
--     'AUCTION' and 'PARTNER_AUCTION' were allowed since V180 and stay allowed.
--   * audit_log_entry.entity_type: V174's list copied verbatim plus CARPOOL_TRANSLATION_CONSENT (27 characters, fits VARCHAR(29)).
-- The carpool feed (teaser/hint) is NOT touched: it carries no free text, so no ETag is reset.
ALTER TABLE carpool_posting ADD COLUMN IF NOT EXISTS translation_consent BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE carpool_posting ADD COLUMN IF NOT EXISTS translation_consent_by UUID NULL;
ALTER TABLE carpool_posting ADD COLUMN IF NOT EXISTS translation_consent_at TIMESTAMP NULL;
ALTER TABLE carpool_posting DROP CONSTRAINT IF EXISTS fk_carpool_posting_translation_consent_by;
ALTER TABLE carpool_posting ADD CONSTRAINT fk_carpool_posting_translation_consent_by FOREIGN KEY (translation_consent_by) REFERENCES member (id);
ALTER TABLE carpool_posting DROP CONSTRAINT IF EXISTS chk_carpool_posting_translation_consent;
ALTER TABLE carpool_posting ADD CONSTRAINT chk_carpool_posting_translation_consent
    CHECK (translation_consent = FALSE OR (translation_consent_by IS NOT NULL AND translation_consent_at IS NOT NULL));
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS carpool_translation_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE content_translation DROP CONSTRAINT IF EXISTS chk_content_translation_type;
ALTER TABLE content_translation ADD CONSTRAINT chk_content_translation_type
    CHECK (content_type IN ('EVENT', 'PARTNER_EVENT', 'AUCTION', 'PARTNER_AUCTION', 'CARPOOL'));
ALTER TABLE content_translation DROP CONSTRAINT IF EXISTS chk_content_translation_field;
ALTER TABLE content_translation ADD CONSTRAINT chk_content_translation_field
    CHECK (field IN ('TITLE', 'SUMMARY', 'DESCRIPTION', 'COVER_IMAGE_ALT', 'NOTES'));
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
                                'CARPOOL_TRANSLATION_CONSENT'));
