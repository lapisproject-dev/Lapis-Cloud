-- V1.9.399 (audit REL-10): request id (idempotent posting) and origin of a journal entry.
-- client_request_id is new, so there are no old conflicts; several NULLs are allowed on PostgreSQL and H2.
-- origin NULL = a row from before this version; it is resolved from the source tables when read, never backfilled.
ALTER TABLE journal_entry ADD COLUMN IF NOT EXISTS client_request_id UUID NULL;
ALTER TABLE journal_entry ADD COLUMN IF NOT EXISTS client_request_fingerprint VARCHAR(64) NULL;
ALTER TABLE journal_entry ADD COLUMN IF NOT EXISTS origin VARCHAR(24) NULL;

ALTER TABLE journal_entry DROP CONSTRAINT IF EXISTS chk_journal_entry_origin;
ALTER TABLE journal_entry ADD CONSTRAINT chk_journal_entry_origin
    CHECK (origin IN ('MANUAL', 'CONTRIBUTION', 'DONATION', 'EVENT_FEE', 'OPEN_ITEM', 'DUNNING_FEE', 'TRAVEL_EXPENSE',
                      'TRAVEL_LTR', 'VOLUNTEER_ALLOWANCE', 'REVERSAL'));

ALTER TABLE journal_entry DROP CONSTRAINT IF EXISTS uq_journal_entry_client_request_id;
ALTER TABLE journal_entry ADD CONSTRAINT uq_journal_entry_client_request_id UNIQUE (client_request_id);
