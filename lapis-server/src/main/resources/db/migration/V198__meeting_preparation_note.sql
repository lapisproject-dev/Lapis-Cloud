-- V1.9.387 "Vorbereitungsnotizen": private notes of the chair and the minute taker of a Sitzung, one per agenda item. See
-- 89-meeting-preparation-note.kuml.kts and docs/architecture/governance-committees.adoc.
-- Purely additive and repeatable: CREATE TABLE IF NOT EXISTS, DROP CONSTRAINT IF EXISTS before every ADD CONSTRAINT, no CASCADE anywhere,
-- no partial index. V1 to V197 are NOT edited (V196 is released with 0.62.0; V197 is on master). V198 may be corrected until it is released.
--   * meeting_preparation_note: at most one note per agenda item; created by the first non-empty save, deleted by saving an empty text
--     (a row never holds an empty body). body is plain text; version starts at 1 and is the optimistic-concurrency token.
--   * meeting_id always equals agenda_item.meeting_id (agenda items never change their Sitzung): checked by the store at write time.
--   * last_author_member_id is the only personal reference; it is set to NULL on erasure (the text stays, see MeetingPreparationNotePersonalData).
--   * No audit entry is written for a note (not even an admin may learn that a note exists), and no ON DELETE CASCADE: the two places that
--     delete an agenda item call MeetingPreparationNoteStore.deleteAllForItemInTx first (a tripwire test pins both).

CREATE TABLE IF NOT EXISTS meeting_preparation_note (
    id UUID NOT NULL PRIMARY KEY,
    meeting_id UUID NOT NULL,
    agenda_item_id UUID NOT NULL,
    body VARCHAR(8000) NOT NULL,
    version BIGINT NOT NULL,
    last_author_member_id UUID NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);

ALTER TABLE meeting_preparation_note DROP CONSTRAINT IF EXISTS uq_meeting_preparation_note_item;
ALTER TABLE meeting_preparation_note ADD CONSTRAINT uq_meeting_preparation_note_item UNIQUE (agenda_item_id);
ALTER TABLE meeting_preparation_note DROP CONSTRAINT IF EXISTS chk_meeting_preparation_note_version;
ALTER TABLE meeting_preparation_note ADD CONSTRAINT chk_meeting_preparation_note_version CHECK (version >= 1);
ALTER TABLE meeting_preparation_note DROP CONSTRAINT IF EXISTS chk_meeting_preparation_note_body;
ALTER TABLE meeting_preparation_note ADD CONSTRAINT chk_meeting_preparation_note_body CHECK (CHAR_LENGTH(body) > 0);
ALTER TABLE meeting_preparation_note DROP CONSTRAINT IF EXISTS fk_meeting_preparation_note_meeting;
ALTER TABLE meeting_preparation_note ADD CONSTRAINT fk_meeting_preparation_note_meeting FOREIGN KEY (meeting_id) REFERENCES meeting (id);
ALTER TABLE meeting_preparation_note DROP CONSTRAINT IF EXISTS fk_meeting_preparation_note_agenda_item;
ALTER TABLE meeting_preparation_note ADD CONSTRAINT fk_meeting_preparation_note_agenda_item FOREIGN KEY (agenda_item_id) REFERENCES agenda_item (id);
ALTER TABLE meeting_preparation_note DROP CONSTRAINT IF EXISTS fk_meeting_preparation_note_last_author;
ALTER TABLE meeting_preparation_note ADD CONSTRAINT fk_meeting_preparation_note_last_author FOREIGN KEY (last_author_member_id) REFERENCES member (id);

CREATE INDEX IF NOT EXISTS idx_meeting_preparation_note_meeting ON meeting_preparation_note (meeting_id);
CREATE INDEX IF NOT EXISTS idx_meeting_preparation_note_author ON meeting_preparation_note (last_author_member_id);
