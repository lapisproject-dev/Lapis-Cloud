-- V1.9.393 Bounded lists (PERF-11, PERF-10). Indexes only, no data change.

-- Vote lookups of one meeting (ConferenceService room poll every 5 s, CommitteeEligibility, MeetingSessionMotionOperations).
CREATE INDEX IF NOT EXISTS idx_vote_meeting_status ON vote (meeting_id, status, closed_at);

-- MotionDecisionLock, MeetingSessionMotionOperations, ProtocolApprovalItems; foreign-key check when an agenda item is deleted.
CREATE INDEX IF NOT EXISTS idx_motion_agenda_item ON motion (agenda_item_id);

-- ProtocolApprovalItems; same foreign-key check on agenda item delete.
CREATE INDEX IF NOT EXISTS idx_resolution_agenda_item ON resolution (agenda_item_id);

-- Donor filter of listJournal/listJournalPage, member financial history, accounting personal data, public transparency reader.
CREATE INDEX IF NOT EXISTS idx_journal_entry_donor ON journal_entry (donor_member_id);

-- Keyset pages of the two append-only logs (listAuditLogPage, listPostalDeliveryLogPage).
CREATE INDEX IF NOT EXISTS idx_dsgvo_audit_log_occurred ON dsgvo_audit_log (occurred_at, id);
CREATE INDEX IF NOT EXISTS idx_postal_delivery_log_dispatched ON postal_delivery_log (dispatched_at, id);
