-- V1.9.399 (audit F06): the link between a journal entry and its reversal. A table of its own, not a self reference on journal_entry:
-- the organization restore orders rows of one table by primary key, so a self reference could fail there. The link hangs on the reversal,
-- the original row is never written. UNIQUE(reversed_entry_id) is the database guarantee "at most one reversal per entry".
CREATE TABLE IF NOT EXISTS journal_entry_reversal (
    reversal_entry_id  UUID          NOT NULL PRIMARY KEY REFERENCES journal_entry (id),
    reversed_entry_id  UUID          NOT NULL REFERENCES journal_entry (id),
    reason             VARCHAR(1000) NULL,
    created_by         UUID          NULL REFERENCES member (id),
    created_at         TIMESTAMP     NOT NULL,
    CONSTRAINT uq_journal_entry_reversal_reversed UNIQUE (reversed_entry_id),
    CONSTRAINT chk_journal_entry_reversal_not_self CHECK (reversal_entry_id <> reversed_entry_id)
);

-- Reversals booked before this version (open items and LTR travel payouts), taken only from foreign key columns, never guessed from the
-- voucher text. reason stays NULL for them. A pair that is not unique is left out.
INSERT INTO journal_entry_reversal (reversal_entry_id, reversed_entry_id, reason, created_by, created_at)
SELECT DISTINCT s.reversal_journal_entry_id, s.journal_entry_id, CAST(NULL AS VARCHAR(1000)), je.created_by, je.created_at
FROM open_item_settlement s
         JOIN journal_entry je ON je.id = s.reversal_journal_entry_id
WHERE s.journal_entry_id IS NOT NULL
  AND s.journal_entry_id <> s.reversal_journal_entry_id
  AND (SELECT COUNT(DISTINCT x.reversal_journal_entry_id) FROM open_item_settlement x WHERE x.journal_entry_id = s.journal_entry_id) = 1
  AND (SELECT COUNT(DISTINCT x.journal_entry_id) FROM open_item_settlement x WHERE x.reversal_journal_entry_id = s.reversal_journal_entry_id) = 1;

INSERT INTO journal_entry_reversal (reversal_entry_id, reversed_entry_id, reason, created_by, created_at)
SELECT DISTINCT n.reversal_journal_entry_id, n.journal_entry_id, CAST(NULL AS VARCHAR(1000)), je.created_by, je.created_at
FROM open_item_netting n
         JOIN journal_entry je ON je.id = n.reversal_journal_entry_id
WHERE n.journal_entry_id IS NOT NULL
  AND n.journal_entry_id <> n.reversal_journal_entry_id
  AND NOT EXISTS (SELECT 1 FROM journal_entry_reversal r
                  WHERE r.reversal_entry_id = n.reversal_journal_entry_id OR r.reversed_entry_id = n.journal_entry_id);

INSERT INTO journal_entry_reversal (reversal_entry_id, reversed_entry_id, reason, created_by, created_at)
SELECT o.cancellation_journal_entry_id, o.creation_journal_entry_id, CAST(NULL AS VARCHAR(1000)), je.created_by, je.created_at
FROM open_item o
         JOIN journal_entry je ON je.id = o.cancellation_journal_entry_id
WHERE o.creation_journal_entry_id IS NOT NULL
  AND o.creation_journal_entry_id <> o.cancellation_journal_entry_id
  AND NOT EXISTS (SELECT 1 FROM journal_entry_reversal r
                  WHERE r.reversal_entry_id = o.cancellation_journal_entry_id OR r.reversed_entry_id = o.creation_journal_entry_id);

INSERT INTO journal_entry_reversal (reversal_entry_id, reversed_entry_id, reason, created_by, created_at)
SELECT p.reversal_journal_entry_id, p.journal_entry_id, CAST(NULL AS VARCHAR(1000)), je.created_by, je.created_at
FROM travel_expense_ltr_payout p
         JOIN journal_entry je ON je.id = p.reversal_journal_entry_id
WHERE p.journal_entry_id <> p.reversal_journal_entry_id
  AND NOT EXISTS (SELECT 1 FROM journal_entry_reversal r
                  WHERE r.reversal_entry_id = p.reversal_journal_entry_id OR r.reversed_entry_id = p.journal_entry_id);
