-- Welle V1.9.366 (stage 3 wave 7): room option "knocking at occupied tables". Describes the ROOM, never a person.
-- Knock requests, answers and grants are NEVER stored (memory only: EncounterKnockState). Dedicated V187: V186 is on the pushed master.
-- Purely additive, H2 MODE=PostgreSQL- and Postgres-compatible. Default FALSE keeps every existing room as it was. No time fields.
ALTER TABLE encounter_space ADD COLUMN IF NOT EXISTS knocking_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE encounter_space DROP CONSTRAINT IF EXISTS chk_encounter_space_knocking;
ALTER TABLE encounter_space ADD CONSTRAINT chk_encounter_space_knocking
    CHECK (knocking_enabled = FALSE OR (profile = 'ASSEMBLY' AND tables_enabled = TRUE));
