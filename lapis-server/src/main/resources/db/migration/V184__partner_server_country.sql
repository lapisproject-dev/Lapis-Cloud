-- V1.9.357 "Fremdserver und Land der Organisation": the organisation's own country code (public self-declaration) and the cached
-- country of partner and discovered servers (foreign data, validated on write AND on read). See 11-organization-settings.kuml.kts,
-- 79-partner-servers.kuml.kts and docs/architecture/partner-server-feed.adoc.
-- VARCHAR(2), not CHAR(2): same pattern as activism_notice_country (V133); CHAR pads with blanks on H2 and does not match Exposed's varchar.
-- No CHECK constraint: an older backup must never fail on it; the value is validated by the code on write and on restore.
-- Purely additive and repeatable.

ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS country_code VARCHAR(2);
ALTER TABLE partner_server ADD COLUMN IF NOT EXISTS remote_country_code VARCHAR(2);
ALTER TABLE partner_discovered_server ADD COLUMN IF NOT EXISTS remote_country_code VARCHAR(2);

-- Forces ONE full fetch: otherwise an unchanged feed answers 304 forever and the country would never be learned.
UPDATE partner_server SET etag = NULL;
UPDATE partner_discovered_server SET etag = NULL;
