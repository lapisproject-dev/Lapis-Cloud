-- V1.9.351 (T5c): partner auction hint titles may be translated. V1..V181 untouched (V181 is on the pushed master).
--   * auction.translation_consent_text_version: which consent text the seller agreed to. 1 = text of T5b (this server only),
--     2 = text incl. partner servers. Only version >= 2 is announced in the auction feed. Existing rows keep 1. Written only by
--     AuctionTranslationConsent.
--   * auction pull ETags reset (defensive: the first pull after the upgrade is parsed in full with the new header).
ALTER TABLE auction ADD COLUMN IF NOT EXISTS translation_consent_text_version SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE auction DROP CONSTRAINT IF EXISTS chk_auction_translation_consent_text_version;
ALTER TABLE auction ADD CONSTRAINT chk_auction_translation_consent_text_version CHECK (translation_consent_text_version >= 1);
UPDATE partner_server SET auction_pull_etag = NULL;
