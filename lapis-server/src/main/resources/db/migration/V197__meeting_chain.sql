-- V1.9.386 (meeting chain): V1..V196 untouched (V196 released with 0.62.0). Purely additive, portable between H2 (MODE=PostgreSQL) and PostgreSQL.
--   * committee.other_business_default: whether new Sitzungen get the "Sonstiges (ohne Beschlüsse)" item (existing committees: yes).
--   * agenda_item.kind: OTHER_BUSINESS added to the CHECK (VARCHAR(16) holds it).
--   * meeting_series_template_item.kind: REGULAR or OTHER_BUSINESS.
--   * idx_meeting_previous: plain (NOT unique) index for the "successor" / "no successor yet" lookups; legacy data may hold several successors.
-- No data migration: existing Sitzungen get no "Sonstiges" and are not chained afterwards.
ALTER TABLE committee ADD COLUMN IF NOT EXISTS other_business_default BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE agenda_item DROP CONSTRAINT IF EXISTS chk_agenda_item_kind;
ALTER TABLE agenda_item ADD CONSTRAINT chk_agenda_item_kind CHECK (kind IN ('REGULAR', 'NEXT_MEETING', 'ELECTION_PREP', 'OTHER_BUSINESS'));
ALTER TABLE meeting_series_template_item ADD COLUMN IF NOT EXISTS kind VARCHAR(16) NOT NULL DEFAULT 'REGULAR';
ALTER TABLE meeting_series_template_item DROP CONSTRAINT IF EXISTS chk_meeting_series_template_kind;
ALTER TABLE meeting_series_template_item ADD CONSTRAINT chk_meeting_series_template_kind CHECK (kind IN ('REGULAR', 'OTHER_BUSINESS'));
CREATE INDEX IF NOT EXISTS idx_meeting_previous ON meeting (previous_meeting_id);
