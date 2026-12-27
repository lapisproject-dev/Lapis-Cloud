// Audit log domain (V0.5.3, GoBD-Revisionssicherheit) -- a manipulation-evident, append-only
// audit trail for security-/legally-relevant mutations, building on the Kassenbuch GoBD-Vorstufe
// from V0.3.5 (see 10-accounting.kuml.kts's own "Kassenbuch" comment, which explicitly deferred
// "full GoBD tamper-evidence (hash-chaining, retention enforcement, audit-log infrastructure,
// TSE/Kassensicherungsverordnung integration)" to this wave).
//
// **This is a starting point for research, not a legal specification.** Every claim below about
// what GoBD Nachvollziehbarkeit/Nachpruefbarkeit/Unveraenderbarkeit actually requires -- the
// hash-chain mechanism being a sufficient tamper-evidence measure, "no purge path" being an
// adequate way to satisfy GoBD's multi-year retention expectation (no explicit archival/legal-hold
// policy exists), and this wave's bounded MUST/SHOULD/OUT-OF-SCOPE entity coverage being the right
// line to draw -- is the current *understanding* of GoBD (and, where BoardMembership/Transparenz-
// register/§25 PartG entries are concerned, the underlying company/party-law obligations too) at
// the time this wave was written, not a reviewed legal conclusion. **Verify against the current
// GoBD text and, ideally, a GoBD-erfahrener Steuerberater/Wirtschaftspruefer or lawyer before
// relying on this for a real Verein/Partei's actual Aussenpruefung.** This mirrors the same
// disclaimer class already established by
// [network.lapis.cloud.server.rpc.PartyDonationComplianceCalculator] (§25 PartG) and
// [ReserveType.FREIE_RUECKLAGE][network.lapis.cloud.shared.domain.ReserveType]/
// [UseOfFundsCalculator.TIMELY_USE_YEARS] -- see that calculator's own KDoc for the fuller
// rationale of why this codebase treats "current best understanding, explicitly flagged" as
// preferable to either silence or false confidence.
//
// GENUINELY SEPARATE from dsgvo_audit_log (04-dsgvo.kuml.kts) -- the two logs serve different
// legal purposes and are deliberately never merged:
//   - dsgvo_audit_log: DSGVO Art. 5(2) accountability record of erasure/export ACTIONS taken on a
//     data subject's personal data (who exported/erased what, when) -- see that file's own header.
//   - audit_log_entry (this file): GoBD Nachvollziehbarkeit/Nachpruefbarkeit/Unveraenderbarkeit
//     record of security-/legally-relevant business-data MUTATIONS (who changed which
//     JournalEntry/Resolution/BoardMembership, with a before/after snapshot), hash-chained for
//     tamper-evidence. Neither log's rows ever reference the other.
//
// Scope decision for this wave (bounded, not "best effort over everything" -- see
// network.lapis.cloud.server.audit.AuditLogRecorder / AccountingService / GovernanceService /
// ElectionService / SystemicConsensusService / BoardMembershipEvents / BoardMembershipService
// KDoc for the exact call sites):
//   MUST (structurally lueckenlos): JournalEntry lifecycle (CREATE on saveDraftEntry/
//   postJournalEntry, POST on postDraftEntry) -- Kassenbuch-Bewegungen are Postings *within* a
//   JournalEntry and are therefore automatically covered, no separate entity type needed.
//   SHOULD (bounded, but genuinely gapless within that bound -- see auditResolutionCreate/
//   auditBoardMembershipCreate/auditBoardMembershipEnd KDoc for the review finding this closed):
//   Resolution (CREATE only -- resolutions are never mutated after recording -- at EVERY path
//   that inserts one: GovernanceService.recordResolution/resolveMotion/closeVote,
//   ElectionService.tally, SystemicConsensusService.evaluate, all funnelled through the single
//   insertResolutionRow write path), the §25 PartG donation-compliance verdict (CREATE, only for
//   the ALLOWED verdicts that actually reach a committed JournalEntry -- a PROHIBITED attempt
//   rolls back the whole transaction before any audit row could survive, see AuditLogRecorder
//   KDoc), and Transparenzregister BoardMembership changes (CREATE on
//   BoardMembershipService.appointBoardMember/GovernanceService.addCommitteeMember's
//   EXECUTIVE_BOARD co-option path/ElectionService.tally's EXECUTIVE_BOARD winner-seating; UPDATE
//   on BoardMembershipService.endBoardMembership/GovernanceService.endCommitteeMembership's
//   EXECUTIVE_BOARD removal path -- every BoardMembershipEvents.recordBoardJoin/recordBoardLeave
//   call site is audited, not just the administrative one).
//   EXPLICITLY OUT OF SCOPE this wave: LedgerAccount/CostCenter/ExternalDonor master-data CRUD,
//   Election/SystemicConsensus/Vote internals (everything except the Resolution/BoardMembership
//   they produce, per the coverage above), Contribution, Document/Mailing, Member CRUD, and
//   any retention/archival/TTL policy -- no purge path exists at all (see AuditLogPersonalData
//   KDoc), which this wave's current understanding takes to be a sufficient way to avoid
//   contradicting GoBD's multi-year retention expectation by omission. That is NOT the same as a
//   reviewed retention policy (legal-hold triggers, an actual minimum/maximum retention period,
//   archival once retention lapses) -- see this file's own top-of-file legal-verification
//   disclaimer; a real deployment needs that policy confirmed, not just "we never delete anything".
//
// Hash-chain mechanism (concept only -- the actual SHA-256 computation lives in
// network.lapis.cloud.server.audit.AuditHashChain, this model only carries the persisted shape):
// every audit_log_entry row stores its own entry_hash plus the *previous* row's hash
// (previous_entry_hash, NULL only for the very first/"genesis" row) -- a later row's stored
// previous_entry_hash must equal the immediately-preceding row's entry_hash, and any row's stored
// entry_hash must equal a fresh recomputation over that row's own fields. Tampering with any single
// row (including deleting one outright, which breaks the sequence_number's gapless-ness) is
// therefore algorithmically detectable by re-walking the chain -- see
// network.lapis.cloud.shared.rpc.IAuditLogService.verifyChainIntegrity.
//
// Genesis-singleton-row pattern, directly mirroring 11-organization-settings.kuml.kts's
// organization_settings (same "exactly one row by convention, seeded once, fixed sentinel id"
// idiom): audit_log_chain_state holds exactly one row (id =
// 00000000-0000-0000-0000-0000000000f3, the next unused '...-0000-0000000000fN' sentinel after
// organization_settings's own '...-f2') carrying last_sequence_number/last_entry_hash. A
// `SELECT ... FOR UPDATE` lock on THIS ONE row (not "the last audit_log_entry row ORDER BY
// sequence_number DESC LIMIT 1 FOR UPDATE", which locks nothing on an empty table and would leave
// the very first insert racy) is what serializes concurrent audit-log writers -- see
// network.lapis.cloud.server.audit.AuditLogRecorder KDoc for the full mechanism and its
// deadlock-avoidance contract (this lock must always be taken LAST in a transaction).
//
// entity_id (on audit_log_entry) is deliberately a plain UUID column with NO «Column».fkEntity /
// no association -- it is a polymorphic pointer whose target table depends on entity_type
// (JOURNAL_ENTRY/RESOLUTION/BOARD_MEMBERSHIP/PARTY_DONATION_VERDICT, the last of which also points
// at a journal_entry row), so no single FK constraint could express it. Documented, accepted
// modelling gap -- see the file-header note in AuditLogRecorder for the practical consequence
// (none of these referenced entities are ever deleted in this codebase, so an orphaned entity_id
// is a theoretical, not practical, concern).
//
// DSGVO: audit_log_entry.actor_member_id is the ONLY member-FK-bearing column this domain adds --
// see network.lapis.cloud.server.dsgvo.AuditLogPersonalData for its export/erasure coverage
// (retained unconditionally, same GoBD-overrides-erasure reasoning as AccountingPersonalData, in
// fact stronger: anonymizing the actor would undermine the very accountability trail this table
// exists to provide).
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "AuditLog") {
    applyProfile(ermMappingProfile)

    // Foundation-owned stub — id-only, mirrors the cross-domain-stub pattern established by every
    // prior domain's own Member stub. Only exists here so UmlToErmTransformer can resolve
    // audit_log_entry.actor_member_id's FK target within this single-file evaluation.
    val member = classOf(name = "Member") {
        stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // Reuses foundation's AccountRole literal set (00-foundation.kuml.kts) — modelled locally
    // here too since kUML has no cross-file model-import mechanism (each domain script is
    // evaluated independently), same re-declaration idiom 04-dsgvo.kuml.kts's own dsgvo_audit_log
    // .actor_role already establishes. Nullable here too, for the same reason: a future SYSTEM/job
    // actor has no member role at all.
    val accountRole = enumOf(name = "AccountRole") {
        literal(name = "MEMBER")
        literal(name = "BOARD")
        literal(name = "TREASURER")
        literal(name = "ADMIN")
    }

    // Literal order is load-bearing: AuditLogSchemaDriftTest asserts ErmDataType.Enum.values in
    // exactly this order, matching network.lapis.cloud.shared.domain.AuditAction. Additively
    // extensible -- same "cheap to extend, expensive to reorder" note every other domain enum in
    // this codebase carries. VOID (Security-Fund, Welle V1.4.12) was appended LAST -- the Storno
    // mechanism this comment previously only anticipated; see AuditAction's own KDoc for the one
    // writer (VolunteerAllowanceService.voidPaperDeclaration).
    val auditAction = enumOf(name = "AuditAction") {
        literal(name = "CREATE")
        literal(name = "UPDATE")
        literal(name = "POST")
        literal(name = "VOID")
        literal(name = "DEADLINE_CHANGED") // V1.9.396 (V200)
        literal(name = "AUTO_CLOSED") // V1.9.396 (V200)
    }

    // The entity kinds this wave's bounded scope audits -- see file header. Literal order is
    // load-bearing: AuditLogSchemaDriftTest asserts ErmDataType.Enum.values in exactly this order,
    // matching network.lapis.cloud.shared.domain.AuditEntityType. CONFERENCE_RECORDING (V1.0
    // Videokonferenzen Wave 2 "Aufzeichnung") was appended LAST, after the original four -- see
    // that domain's own ConferenceRecordingService KDoc for why start/stop are audited (this
    // wave's own §32 BGB/GoBD framing: "who started recording this meeting, when" is precisely the
    // fact that must be provable). CONFERENCE_STREAM/CONFERENCE_STREAM_DESTINATION (V1.0
    // Videokonferenzen Wave 3 "Externes Streaming") were appended LAST after that, in this order --
    // see 29-conference-streaming.kuml.kts file header for the same audit rationale applied to
    // destination-credential CRUD and stream start/pause/resume/stop. entity_type's column width
    // (see this file's audit_log_entry.entity_type below) was widened from VARCHAR(22) to
    // VARCHAR(29) to fit CONFERENCE_STREAM_DESTINATION, the new longest literal -- CONFERENCE_ROOM
    // (V1.0 Videokonferenzen Wave 5 "Föderations-Gastbeitritt", appended LAST after that) fits
    // within the existing VARCHAR(29) width, no further widening needed. SOCIAL_POST (Soziales
    // Netzwerk, Welle V1.1.5) was appended LAST after that. ORGANIZATION_SETTINGS (Welle V1.2.1
    // "Zahlungs-Fundament", Security Round 1, 2026-08-19, MAJOR-2) was appended LAST after that --
    // network.lapis.cloud.server.rpc.OrganizationSettingsService.updateOrganizationSettings audits
    // changes to the payment-account mapping (paymentBankAccountId/paymentFeeAccountId/
    // contributionIncomeAccountId), see that method's own KDoc. 21 chars, fits within the existing
    // VARCHAR(29) width, no further widening needed. Additive append only --
    // never reorder existing literals, see this enum's own "cheap to extend, expensive to reorder"
    // note class-wide. BANK_STATEMENT_IMPORT (Welle V1.4.5.1 "Kontoauszugs-Import") is appended
    // LAST after that -- BankStatementImportService writes one CREATE entry per completed import,
    // entityId = the new bank_statement_import row's id. ACCOUNTING_EXPORT_CONNECTION (Welle
    // V1.4.5.3) was appended LAST after that. ACCOUNTING_EXPORT_RUN/ACCOUNTING_EXPORT_MAPPING
    // (Security review Runde 3, Befund 4, 2026-09-07) were appended LAST after that, in this order
    // -- AccountingExportService.startExport/abortRun/retryFailed previously wrote no audit entry
    // at all, closing the same forensic gap the file header describes for every other entity kind
    // here (a run's retryFailed is precisely what resends items after an abort, see
    // AuditEntityType.ACCOUNTING_EXPORT_RUN KDoc). 22/25 chars respectively, both fit within the
    // existing VARCHAR(29) width, no further widening needed.
    val auditEntityType = enumOf(name = "AuditEntityType") {
        literal(name = "JOURNAL_ENTRY")
        literal(name = "PARTY_DONATION_VERDICT")
        literal(name = "RESOLUTION")
        literal(name = "BOARD_MEMBERSHIP")
        literal(name = "CONFERENCE_RECORDING")
        literal(name = "CONFERENCE_STREAM")
        literal(name = "CONFERENCE_STREAM_DESTINATION")
        literal(name = "CONFERENCE_ROOM")
        literal(name = "SOCIAL_POST") // Soziales Netzwerk, Welle V1.1.5 -- rechtliche Entfernung + Melde-Entscheidung
        literal(name = "ORGANIZATION_SETTINGS") // Welle V1.2.1, Security Round 1 -- Konten-Zuordnungs-Aenderung
        literal(name = "SEPA_MANDATE") // Welle V1.2.2 SEPA-Lastschriftmandate -- Mandat Grant/Revoke/Ablauf, siehe SepaMandateSnapshot KDoc
        literal(name = "SEPA_DEBIT_BATCH") // Welle V1.2.2 SEPA-Lastschriftmandate -- Batch-Statusuebergaenge, siehe SepaDebitBatchSnapshot KDoc
        literal(name = "DUNNING_NOTICE") // Welle V1.2.7 Automatisiertes Mahnwesen -- siehe DunningService/DunningPoller KDoc
        literal(name = "MEMBER") // Welle V1.2.12 Mitgliederverwaltung -- privilegierte Aenderungen, siehe MemberChangeSnapshot KDoc
        literal(name = "PAYMENT_TRANSACTION") // Welle V1.2.8 PSP-Checkout (Stripe) -- siehe PaymentTransactionSnapshot KDoc
        literal(name = "API_KEY") // Welle V1.3.1 "API-Fundament, lesend" -- ApiKeyService.issueApiKey/revokeApiKey/reissueApiKey
        literal(name = "WEBHOOK_ENDPOINT") // Welle V1.3.2 "Webhooks" (ausgehend) -- WebhookService lifecycle + WebhookDeliveryPoller auto-deactivation
        literal(name = "BANK_STATEMENT_IMPORT") // Welle V1.4.5.1 "Kontoauszugs-Import" -- BankStatementImportService writes one CREATE entry per completed import; 21 chars, fits within the existing VARCHAR(29) width
        literal(name = "ACCOUNTING_EXPORT_CONNECTION") // Welle V1.4.5.3 "lexoffice-Live-Anbindung" -- AccountingExportService.setToken/removeToken/acknowledgeZeroVat; 28 chars, fits within the existing VARCHAR(29) width
        literal(name = "ACCOUNTING_EXPORT_RUN") // Security review Runde 3, Befund 4 -- AccountingExportService.startExport/abortRun/retryFailed; 22 chars, fits within the existing VARCHAR(29) width
        literal(name = "ACCOUNTING_EXPORT_MAPPING") // Security review Runde 3, Befund 4 -- AccountingExportService.mapAccount; 25 chars, fits within the existing VARCHAR(29) width
        literal(name = "CONTRIBUTION_RELIEF_REQUEST") // Welle V1.4.10 "Beitragsvergünstigungen" -- ContributionReliefService state-transition writes; 27 chars, fits within the existing VARCHAR(29) width
        literal(name = "TRAVEL_EXPENSE_REPORT") // Welle V1.4.11 "Reisekostenabrechnung" -- TravelExpenseService state-transition writes; 22 chars, fits within the existing VARCHAR(29) width
        literal(name = "VOLUNTEER_ALLOWANCE_PAYMENT") // Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale" -- VolunteerAllowanceService state-transition writes; 27 chars, fits within the existing VARCHAR(29) width
        literal(name = "VOLUNTEER_DECLARATION") // Welle V1.4.12 -- self-declaration writes (declareSelf/recordPaperDeclaration); named this way, NOT the more literal VOLUNTEER_ALLOWANCE_SELF_DECLARATION (36 chars) or VOLUNTEER_ALLOWANCE_DECLARATION (31 chars), because both exceed the VARCHAR(29) width -- 21 chars, fits
        literal(name = "BANK_ACCOUNT") // Welle V1.4.14 "Mehrere Bankkonten" -- BankAccountStore create/update/delete/setDefault writes; 12 chars, fits within the existing VARCHAR(29) width
        literal(name = "OPEN_ITEM") // Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung" -- OpenItemService writes; 9 chars, fits within VARCHAR(29)
        literal(name = "OPEN_ITEM_NETTING") // Welle V1.4.15 -- OpenItemService.executeNetting/reverseNetting writes; 17 chars, fits within VARCHAR(29)
        literal(name = "RECEIVABLE_DUNNING_NOTICE") // Welle V1.4.15 -- ReceivableDunningEngine writes; 25 chars, fits within VARCHAR(29)
        literal(name = "DOCUMENT") // Welle V1.9.1 "Zugriffsrechte fuer Dokumente und Ordner" -- DocumentService.createDocument/setDocumentAccessLevel/deleteDocument (as VOID) writes; 8 chars, fits within VARCHAR(29)
        literal(name = "DOCUMENT_FOLDER") // Welle V1.9.1 -- DocumentService.createFolder/setFolderAccessLevel writes (plus one DOCUMENT/UPDATE per cascaded document); 15 chars, fits within VARCHAR(29)
        literal(name = "ARTICLE") // Welle V1.4.34 "Nachrichten-/Artikel-Modul mit redaktionellem Workflow" -- ArticleService.submitArticle/approveArticle/rejectArticle/unpublishArticle writes; 7 chars, fits within VARCHAR(29)
        literal(name = "REGIONAL_CHAPTER") // Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- RegionalChapterService.createChapter/renameChapter/deleteChapter writes (deleteChapter uses action=VOID); 16 chars, fits within VARCHAR(29)
        literal(name = "REGIONAL_CHAPTER_OFFICER") // Welle V1.9.13 -- RegionalChapterService.grantOfficer/revokeOfficer writes; 24 chars, fits within VARCHAR(29)
        literal(name = "MEMBERSHIP_TIER") // Welle V1.9.18 "Verwaltung der Mitgliedschaftsstufen" -- ContributionService.createMembershipTier/updateMembershipTier writes; 15 chars, fits within VARCHAR(29)
        literal(name = "POLL") // Welle V1.9.30 "Umfragen auf LTR-Basis" -- PollService.createPoll/closePoll/abortPoll writes (abortPoll uses action=VOID); individual responses are NEVER audited; 4 chars, fits within VARCHAR(29)
        literal(name = "ENCOUNTER_SPACE") // Welle V1.9.61 "Begegnungsraum" -- EncounterSpaceService/EncounterSpacePoller write configuration changes and open/close (actor = office holder or null for the poller); entering/leaving/removing is NEVER audited (Art. 9); 15 chars, fits within VARCHAR(29)
        literal(name = "EVENT") // Welle V1.9.82 "Veranstaltungs-Feed, Archiv und Import" -- EventImporter writes one EVENT/CREATE entry per imported event (after = {"imported":true,"slug":...}); normal createEvent is NOT audited; 5 chars, fits within VARCHAR(29)
        literal(name = "EVENT_IMPORT") // Welle V1.9.82 -- one summary entry per committed import run (after = counts + payload SHA-256); 12 chars, fits within VARCHAR(29)
        literal(name = "COMMITTEE_MEMBERSHIP") // Welle V1.9.102 "Gremien, Welle B" -- CommitteeSeatLifecycle writes one UPDATE entry per committee seat ended automatically by a member status change (system actor, ids/enums/dates only); Welle V1.9.103 "election succession" also writes CREATE (seat started by an election) and UPDATE (seat ended by an election) entries, no new literal; 20 chars, fits within VARCHAR(29)
        literal(name = "ARTICLE_IMPORT") // Welle V1.9.105 "Artikel-Import" -- ArticleImporter writes one summary entry per committed import run (after = counts + payload SHA-256; single articles are audited as ARTICLE/CREATE); never carries text or bylines; 14 chars, fits within VARCHAR(29)
        literal(name = "ARTICLE_BULK_APPROVED") // Welle V1.9.106 "Artikel-Import, Nachbesserung" -- ArticleBulkApprover writes ONE entry per bulk approval call that approved at least one article (after = counts + batch ids + approved article ids; never a title or text); 21 chars, fits within VARCHAR(29)
        literal(name = "ARTICLE_IMPORT_IMAGES_APPLIED") // Welle V1.9.106 -- ArticleImportImages writes ONE entry per image commit that applied at least one cover (entityId = import batch id; after = counts + article ids; never a file name); exactly 29 chars = VARCHAR(29), the longest literal
        literal(name = "MAILING_LIST") // Welle V1.9.111 "Dynamische Mailinglisten" -- MailingService writes CREATE (list created, kind + mandatory + rule) and UPDATE (rule changed) entries; snapshot = kind, mandatory flag and the rule JSON (enums and committee/tier ids only, never a name or address); 12 chars, fits within VARCHAR(29)
        literal(name = "MAILING_MESSAGE") // Welle V1.9.111 -- MailingDeliveryWorker writes ONE POST entry when the recipients of a message to a DYNAMIC list were resolved (after = list id, rule JSON, recipient count, mandatory flag; never a member id, name or address); 15 chars, fits within VARCHAR(29)
        literal(name = "COMMITTEE") // Welle V1.9.112 -- GovernanceService.setCommitteeMembershipRule / createCommittee (rule mode): committee id, mode, canonical rule, counts -- never a member id or name; 9 chars, fits within VARCHAR(29)
        literal(name = "TRAVEL_EXPENSE_SEPA_BATCH") // Welle V1.9.123 "SEPA-Ueberweisungsdatei fuer Reisekosten" -- TravelExpenseSepaExport writes one CREATE entry per generated pain.001 file: batch id, counts, cents, date, report ids -- never an IBAN or a name; 25 chars, fits within VARCHAR(29)
        literal(name = "CARPOOL_PARTICIPATION") // Welle V1.9.125 "Mitfahrten in der Mitfahrerzentrale" -- CarpoolParticipations writes one entry per request/invitation/confirmation/decline/withdrawal: participation id, posting id, initiator, status -- never a name, a place or the meeting note; 21 chars, fits within VARCHAR(29)
        literal(name = "VIDEO_OVERLAY") // Welle V1.9.129 "Video-Overlays" -- VideoOverlayRoutes/VideoOverlayService write one entry per upload/rename/move/delete of a library element: kind, name, pixel size, byte size -- never the access token, the hash or bytes; 13 chars, fits within VARCHAR(29)
        literal(name = "AGREEMENT_TEXT") // Welle V1.9.134 "Vertragstexte" -- AgreementTextAdminService writes one entry per draft save (CREATE/UPDATE) and one POST per publication: event, kind, version label, hash, character count, validity date -- never the text; 14 chars, fits within VARCHAR(29)
        literal(name = "PULPIT_RECORDING") // Welle V1.9.143 "Kanzel-Aufzeichnung" -- PulpitRecordingService/PulpitRecordingCoordinator write one entry per start, stop, automatic stop and deletion: event, reason code, text hashes -- never a participant count, a path, a text or the identity of anybody but the acting person; 16 chars, fits within VARCHAR(29)
        literal(name = "EVENT_CAPTURE") // (re-added in V1.9.227: the model had drifted from the enum)
        literal(name = "TRAVEL_EXPENSE_DOCUMENT") // Welle V1.9.199 "Reisekosten-Unterlagen" -- TravelExpenseDocumentRoutes writes one entry per upload, rename and removal (VOID): title, MIME type, byte size -- never the file content, name or path; 23 chars, fits within VARCHAR(29)
        literal(name = "TENDER") // Welle V1.9.201 "Ausschreibungen" -- TenderService writes one entry per publication, award-motion registration, award, acceptance and cancellation: event, enums and ids only -- never a title, a name, a price or a justification; 6 chars, fits within VARCHAR(29)
        literal(name = "EVENT_REGISTRATION_EXPORT") // (re-added in V1.9.227: the model had drifted from the enum)
        // Welle V1.9.222 "Bildergalerie" -- AttachedImageService/AttachedImageRoutes write one CREATE per added and one VOID per removed picture
        // (re-ordering and captions write none); ids, enums and byte size only -- never a caption, a file name or a storage key; 14 chars.
        literal(name = "ATTACHED_IMAGE")
        // Welle V1.9.227 "Sitzung in der Videokonferenz" -- the Sitzung <-> Veranstaltung link: ANNOUNCED / LINKED (CREATE), UNLINKED (VOID),
        // ALIGNED (UPDATE); ids and enums only -- never a title or a text; 18 chars. PARTG_* / LUPABB_* (V1.9.225/226) had been missing here and are added with this wave.
        literal(name = "PARTG_REPORT_SHEET")
        literal(name = "PARTG_REPORT_POSITION")
        literal(name = "LUPABB_SYNC_RUN")
        literal(name = "LUPABB_SYNC_CONFIG")
        literal(name = "MEETING_EVENT_LINK")
        // Welle V1.9.236 "Sitzungsmodus im Konferenzraum" -- opened / quorum established / agenda moved / attendance adopted; ids, enums and counts only; 15 chars.
        literal(name = "MEETING_SESSION")
        // Welle V1.9.237 "Neue Nachricht" -- one entry per group message (entityId = the committee id, snapshot = the delivered count only); 25 chars.
        literal(name = "DIRECT_MESSAGE_GROUP_SEND")
        // Welle V1.9.244 "Partnerserver P1" -- a partner server was added / switched / removed, a block pattern was set / lifted, the partner list was hidden or shown
        // (hosts and patterns only, never a name from a foreign feed); 14 and 17 chars.
        literal(name = "PARTNER_SERVER")
        literal(name = "PARTNER_BLOCKLIST")
        // Welle V1.9.246 "Aktionen A1" -- an action, a confirmed / rejected contribution, a resolved report, the operator's notice settings (ids, enums,
        // counts and the length + hash of texts only, never free text); max 21 chars. Signals are NEVER audited.
        literal(name = "ACTIVISM_ACTION")
        literal(name = "ACTIVISM_CONTRIBUTION")
        literal(name = "ACTIVISM_REPORT")
        literal(name = "ACTIVISM_SETTINGS")
        literal(name = "PARTG_REPORT_EXPORT")
        literal(name = "DECISION") // V1.9.396 (V200)
        literal(name = "FISCAL_YEAR_CLOSE") // V1.9.399 (V204)
        literal(name = "JOURNAL_POSTING_REJECTION") // V1.9.399 (V204)
        literal(name = "CASH_AUDIT_GRANT") // V1.9.400 (V205)
        literal(name = "CASH_AUDIT_CHAIN_CHECK") // V1.9.400 (V205)
        literal(name = "DONATION_RECEIPT") // V1.9.400 (V205)
        literal(name = "COLLECTIVE_RECEIPT_RUN") // V1.9.400 (V205)
        literal(name = "COLLECTIVE_RECEIPT") // V1.9.400 (V205)
        literal(name = "CERTIFIED_REVERSAL_REJECTION") // V1.9.400 (V205)
        literal(name = "MEMBER_IMPORT") // V1.9.401 (V206)
        literal(name = "MEMBER_EXPORT") // V1.9.401 (V206)
        literal(name = "VOTING_PROXY") // V1.9.402 (V207)
        literal(name = "WRITTEN_RESOLUTION") // V1.9.402 (V208)
        literal(name = "FEDERATION_RELATIONSHIP") // V1.9.403 (V209)
        literal(name = "TRUST_ANCHOR_SIGNING_KEY") // V1.9.403 (V209)
        literal(name = "TRUST_ANCHOR_POOL_MEMBER") // V1.9.403 (V209)
        literal(name = "TRUSTED_EXTERNAL_ANCHOR") // V1.9.403 (V209)
    }

    // Genesis-singleton row (see file header) -- gapless sequence_number + hash-chain
    // race-free continuation point. Exactly one row, seeded directly in V1__baseline.sql at a
    // fixed sentinel id (mirrors organization_settings), never inserted a second time by
    // application code.
    val auditLogChainState = classOf(name = "AuditLogChainState") {
        stereotype("Entity") { "tableName" to "audit_log_chain_state"; "kotlinObjectName" to "AuditLogChainStateTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "lastSequenceNumber", type = "Long") {
            defaultValue = "0"
            stereotype("Column") { "columnName" to "last_sequence_number" }
        }
        // NULL only ever means "no entry written yet" (the pre-genesis state of the singleton
        // row) -- the first audit_log_entry row itself always stores previous_entry_hash = NULL
        // too, see file header.
        attribute(name = "lastEntryHash", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "last_entry_hash"; "sqlType" to "VARCHAR(64)" }
        }
    }

    val auditLogEntry = classOf(name = "AuditLogEntry") {
        stereotype("Entity") { "tableName" to "audit_log_entry"; "kotlinObjectName" to "AuditLogEntryTable" }
        stereotype("Index") {
            "columns" to listOf("sequence_number")
            "unique" to true
            "name" to "uq_audit_log_entry_sequence"
        }
        stereotype("Index") { "columns" to listOf("entity_id"); "name" to "idx_audit_log_entry_entity_id" }
        stereotype("Index") { "columns" to listOf("occurred_at"); "name" to "idx_audit_log_entry_occurred_at" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // Gapless, monotonically increasing, assigned by AuditLogRecorder under the
        // audit_log_chain_state row lock -- see file header. UNIQUE (pinned via the class-level
        // «Index» above, same "single-column UNIQUE via named «Index»" idiom every other domain in
        // this codebase uses, e.g. ledger_account.account_number).
        attribute(name = "sequenceNumber", type = "Long") {
            stereotype("Column") { "columnName" to "sequence_number" }
        }
        attribute(name = "occurredAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "occurred_at" }
        }
        // Nullable -- reserved for a future SYSTEM/job actor with no member. Plain «Column» UUID
        // attribute, not a UML association -- association-derived FK naming would still yield
        // "member_id", but every other domain's own equivalent (dsgvo_audit_log.actor_member_id,
        // journal_entry.created_by) uses the explicit «Column».fkEntity form for consistency, so
        // this follows suit.
        attribute(name = "actorMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "actor_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "actorRole", type = accountRole) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "actor_role"; "enumType" to "network.lapis.cloud.shared.domain.AccountRole" }
        }
        attribute(name = "entityType", type = auditEntityType) {
            stereotype("Column") {
                "columnName" to "entity_type"
                "enumType" to "network.lapis.cloud.shared.domain.AuditEntityType"
            }
        }
        // Deliberately NO «Column».fkEntity / no association -- polymorphic pointer, target table
        // depends on entityType. See file header for the full rationale and its accepted
        // limitation (no DB-level FK constraint backs this column).
        attribute(name = "entityId", type = "UUID") {
            stereotype("Column") { "columnName" to "entity_id" }
        }
        attribute(name = "action", type = auditAction) {
            stereotype("Column") { "columnName" to "action"; "enumType" to "network.lapis.cloud.shared.domain.AuditAction" }
        }
        // Unbounded TEXT, NOT a capped VARCHAR -- a JournalEntrySnapshot's serialized size grows
        // with its Postings list (no cap on posting count anywhere in AccountingService), so ANY
        // fixed VARCHAR length is just a bigger deadline until the same failure recurs. Originally
        // VARCHAR(8000) (mirroring dsgvo_audit_log.outcome_summary), but that was falsified during
        // review: an empirically ordinary ~44-Posting JournalEntry already serializes past 8000
        // chars, and because AuditLogRecorder.record() writes in the SAME transaction as the
        // JournalEntry/Posting insert it accompanies (see that object's KDoc), a snapshot
        // overflowing the column would abort the whole transaction -- silently rejecting a
        // legitimate, balanced business mutation for a reason entirely unrelated to accounting
        // rules. GoBD Vollstaendigkeit also rules out silently truncating the snapshot instead: a
        // half-written before/after JSON payload is a worse audit record than none at all. See
        // AuditLogRecorder/JournalEntrySnapshot KDoc for the full rationale.
        attribute(name = "beforeSnapshot", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "before_snapshot"; "sqlType" to "text" }
        }
        attribute(name = "afterSnapshot", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "after_snapshot"; "sqlType" to "text" }
        }
        attribute(name = "entryHash", type = "String") {
            stereotype("Column") { "columnName" to "entry_hash"; "sqlType" to "VARCHAR(64)" }
        }
        // NULL only for the very first ("genesis") row -- see file header. No CHECK expresses
        // "NULL iff sequence_number == 1" (cross-row invariant); enforced exclusively by
        // AuditLogRecorder always being the sole write path (append-only, no update/delete path at
        // all -- see that object's KDoc and AuditLogImmutabilityTest).
        attribute(name = "previousEntryHash", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "previous_entry_hash"; "sqlType" to "VARCHAR(64)" }
        }
    }
}
