-- Welle V1.9.344 -- instance switch for the just-in-time translation (T3). V1..V177 untouched (V177 is on pushed master).
-- Purely additive, H2 MODE=PostgreSQL- and Postgres-compatible.
--   * organization_settings.translation_enabled: the organisation allows sending public event texts to the operator's translation
--     provider. Default FALSE. Written only by OrganizationTranslationSwitch (via IOrganizationSettingsService.updateTranslationEnabled);
--     forced to FALSE on every restore.
ALTER TABLE organization_settings ADD COLUMN IF NOT EXISTS translation_enabled BOOLEAN NOT NULL DEFAULT FALSE;
