-- Welle V1.9.365 (stage 3 wave 6): room option "video bubbles at tables". Describes the ROOM, never a person.
-- Camera state and camera grants are NEVER stored (memory only: client, LiveKit, EncounterTableState).
-- A dedicated V186 rather than an edit of V185: V185 already lives on master, and editing an applied migration in place would break the
-- Flyway checksum of every local or staging database that has applied it. Purely additive, H2 MODE=PostgreSQL- and Postgres-compatible.
-- Only with the assembly profile, tables and an explicit participant limit of at most 25 (CHECK). NULL would let the server clamp to the
-- conference default, which can be above 25. Default FALSE keeps every existing room as it was.
-- Rollback note: a server image from before V186 could set tables_enabled=false or max_participants above 25 on a row with
-- video_bubbles_enabled=true and violate the CHECK; practically excluded while the instance switch LAPIS_ENCOUNTER_VIDEO_BUBBLES_ENABLED is off.
-- No time fields, hence no entry in time-fields.tsv. No flywayRepair needed; take a backup before deploying.
ALTER TABLE encounter_space ADD COLUMN IF NOT EXISTS video_bubbles_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE encounter_space DROP CONSTRAINT IF EXISTS chk_encounter_space_video_bubbles;
ALTER TABLE encounter_space ADD CONSTRAINT chk_encounter_space_video_bubbles
    CHECK (video_bubbles_enabled = FALSE OR (profile = 'ASSEMBLY' AND tables_enabled = TRUE
           AND max_participants IS NOT NULL AND max_participants <= 25));
