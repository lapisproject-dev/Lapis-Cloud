-- V1.9.346 (translation wave T5): just-in-time machine translation of AUCTION texts (title/description) and partner auction hint titles.
-- V1..V179 are untouched (V179 is on the pushed master). Purely additive; portable between H2 (MODE=PostgreSQL) and PostgreSQL.
--   * auction.translation_consent / _by / _at: the seller's consent (default FALSE). Written only by AuctionTranslationConsent. While the consent
--     is TRUE the decider and the time are set (chk_auction_translation_consent).
--   * auction_received_hint.translation_consent: the EFFECTIVE flag (hop 1 AND origin consent AND supported source language AND clean raw title).
--     Default FALSE, so a hint cached before this migration is never translated.
--   * auction_received_hint.source_lang / translation_key: announced source language and the origin-scoped key (PartnerTranslationKey.ofAuction).
--   * organization_settings.auction_translation_enabled: separate instance switch for auctions (default FALSE).
--   * content_translation.content_type may now be 'AUCTION' or 'PARTNER_AUCTION' (15 characters, fits VARCHAR(16)).
--   * The auction pull ETags are reset: a partner that already sends the new item fields would otherwise answer 304 and the consent would
--     stay FALSE forever.
ALTER TABLE auction ADD COLUMN IF NOT EXISTS translation_consent BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE auction ADD COLUMN IF NOT EXISTS translation_consent_by UUID NULL;
ALTER TABLE auction ADD COLUMN IF NOT EXISTS translation_consent_at TIMESTAMP NULL;
ALTER TABLE auction DROP CONSTRAINT IF EXISTS fk_auction_translation_consent_by;
ALTER TABLE auction ADD CONSTRAINT fk_auction_translation_consent_by FOREIGN KEY (translation_consent_by) REFERENCES member (id);
ALTER TABLE auction DROP CONSTRAINT IF EXISTS chk_auction_translation_consent;
ALTER TABLE auction ADD CONSTRAINT chk_auction_translation_consent
    CHECK (translation_consent = FALSE OR (translation_consent_by IS NOT NULL AND translation_consent_at IS NOT NULL));
ALTER TABLE auction_received_hint ADD COLUMN IF NOT EXISTS translation_consent BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE auction_received_hint ADD COLUMN IF NOT EXISTS source_lang VARCHAR(8) NULL;
ALTER TABLE auction_received_hint ADD COLUMN IF NOT EXISTS translation_key UUID NULL;
CREATE INDEX IF NOT EXISTS idx_auction_received_hint_translation_key ON auction_received_hint (translation_key);
ALTER TABLE auction_received_hint DROP CONSTRAINT IF EXISTS chk_auction_received_hint_source_lang;
ALTER TABLE auction_received_hint ADD CONSTRAINT chk_auction_received_hint_source_lang
    CHECK (source_lang IS NULL OR source_lang IN ('de', 'en', 'es', 'fr', 'it', 'nl', 'pl', 'ru'));
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS auction_translation_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE content_translation DROP CONSTRAINT IF EXISTS chk_content_translation_type;
ALTER TABLE content_translation ADD CONSTRAINT chk_content_translation_type
    CHECK (content_type IN ('EVENT', 'PARTNER_EVENT', 'AUCTION', 'PARTNER_AUCTION'));
UPDATE partner_server SET auction_pull_etag = NULL;
