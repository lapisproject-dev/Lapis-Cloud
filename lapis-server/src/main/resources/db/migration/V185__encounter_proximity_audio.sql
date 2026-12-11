-- Welle V1.9.362 (stage 3 wave 4): room option "proximity audio" (Hoeren in der Naehe). Describes the ROOM, never a person.
-- Positions, subscriptions and proximity relations are NEVER stored (memory only, EncounterProximityCoordinator).
-- A dedicated V185 rather than an edit of V184: V184 is in tag v0.58.0. Purely additive, H2 MODE=PostgreSQL- and Postgres-compatible.
-- Only with the grid map and the ASSEMBLY profile (CHECK). Default FALSE keeps every existing room as it was.
-- Rollback note: a server image from before V185 could set map_enabled=false on a row with proximity_audio_enabled=true and violate the
-- CHECK; practically excluded while the instance switch LAPIS_ENCOUNTER_PROXIMITY_AUDIO_ENABLED is off.
-- No time fields, hence no entry in time-fields.tsv. No flywayRepair needed; take a backup before deploying.
ALTER TABLE encounter_space ADD COLUMN IF NOT EXISTS proximity_audio_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE encounter_space DROP CONSTRAINT IF EXISTS chk_encounter_space_proximity_audio;
ALTER TABLE encounter_space ADD CONSTRAINT chk_encounter_space_proximity_audio
    CHECK (proximity_audio_enabled = FALSE OR (map_enabled = TRUE AND profile = 'ASSEMBLY'));
