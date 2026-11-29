-- Welle V1.9.345 -- translation of partner events (T4). V1..V178 untouched (V178 is on pushed master). Purely additive,
-- H2 MODE=PostgreSQL- and Postgres-compatible.
--   * partner_server.translation_allowed: the operator may switch the translation of one DIRECT partner (and everything reached through it)
--     off. Default TRUE: the switch is a refusal by the operator, the first gate is the author's consent carried by the feed. Written only by
--     PartnerServerStore.setTranslationAllowed.
--   * partner_event.translation_consent: the EFFECTIVE flag (the origin sent consent AND a supported source language AND the raw text passed
--     the hostile-text guard). Default FALSE, so a row cached before this migration is never translated.
--   * partner_event.source_lang: the language the origin announced for title/summary (one of the supported codes, else NULL).
--   * partner_event.translation_key: deterministic, origin-scoped content id (see PartnerTranslationKey). partner_event.id changes with every
--     fetch and cannot serve as the id of a cached translation. NULL on rows cached before this migration; the next hourly fetch fills them.
--   * content_translation.content_type may now be 'PARTNER_EVENT'.
--   * The ETags are reset: a partner that already sends the new fields would otherwise answer 304 and the consent would stay FALSE forever.
ALTER TABLE partner_server ADD COLUMN IF NOT EXISTS translation_allowed BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE partner_event ADD COLUMN IF NOT EXISTS translation_consent BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE partner_event ADD COLUMN IF NOT EXISTS source_lang VARCHAR(8) NULL;
ALTER TABLE partner_event ADD COLUMN IF NOT EXISTS translation_key UUID NULL;
CREATE INDEX IF NOT EXISTS idx_partner_event_translation_key ON partner_event (translation_key);
ALTER TABLE partner_event DROP CONSTRAINT IF EXISTS chk_partner_event_source_lang;
ALTER TABLE partner_event ADD CONSTRAINT chk_partner_event_source_lang
    CHECK (source_lang IS NULL OR source_lang IN ('de', 'en', 'es', 'fr', 'it', 'nl', 'pl', 'ru'));
ALTER TABLE content_translation DROP CONSTRAINT IF EXISTS chk_content_translation_type;
ALTER TABLE content_translation ADD CONSTRAINT chk_content_translation_type CHECK (content_type IN ('EVENT', 'PARTNER_EVENT'));
UPDATE partner_server SET etag = NULL;
UPDATE partner_discovered_server SET etag = NULL;
