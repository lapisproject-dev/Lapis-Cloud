// Welle V1.4.3.1 "Veranstaltungen: Kernschleife + Anmeldegebuehren-Zahlung" -- see
// network.lapis.cloud.server.events.* for the store/policy/submission/waitlist logic,
// network.lapis.cloud.server.rpc.EventFeePostingBridge for the accounting bridge,
// network.lapis.cloud.server.dsgvo.EventPersonalData for Auskunft/Loeschung, and
// network.lapis.cloud.shared.rpc.IEventService for the authenticated RPC-facing surface (the
// unauthenticated public registration path is `network.lapis.cloud.server.routes
// .registerEventPublicRoutes`, a classic server-rendered <form>, no RPC involved -- see that file's
// own KDoc).
//
// **This file models exactly two new tables.** `event` is a publicly announceable happening with an
// optional participation fee and an optional capacity; `event_registration` is one person's claim on
// a seat (or a waitlist slot), either a member or a name+email guest.
//
// **Why NOT `meeting`** (05-governance.kuml.kts, see also 22-session.kuml.kts): a meeting has a
// mandatory `committee_id` FK and models a governance BODY's sitting -- agenda, resolutions, minutes,
// attendance duty. A public event (a Sommerfest, an Infostand, a public lecture) belongs to no
// committee, produces no resolution, and carries no attendance duty. Making `committee_id` nullable
// to also cover this case would weaken the governance invariant "every meeting belongs to a
// committee" for a use case that was never that in the first place.
//
// **Why NOT `external_donor` for a guest registration** (10-accounting.kuml.kts): that entity exists
// for §25 PartG/§10b EStG donation bookkeeping (Spendenquittungen, Rechenschaftsbericht) -- routing
// a Sommerfest guest through it would create a spurious §25 PartG compliance record with a twelve-
// month lag before anyone notices it is wrong. It is also structurally incompatible:
// `chk_payment_checkout_session_embed_anonymous` requires `donor_category = 'ANONYMOUS'` for the
// embed/donation path, which means storing NEITHER name NOR email -- the exact opposite of what an
// event registration needs to record.
//
// **Why `event_registration.active_participant_key`, not a Postgres partial unique index.** H2's
// MODE=PostgreSQL -- the mode the WHOLE test suite runs against (`DatabaseConfig.kt`) -- rejects a
// partial unique index (`CREATE UNIQUE INDEX ... WHERE`, verified empirically in
// `V8__sepa_mandates.sql`/`V9__dunning.sql`'s own Review-Round-1 comment) and rejects the generated-
// column workaround too (Postgres requires `STORED`, H2 rejects `STORED` outright -- mutually
// exclusive, no single statement satisfies both engines). `V8__sepa_mandates.sql` names the only
// portable alternative -- an application-maintained shadow column -- and explicitly deferred it there
// only because `SepaMandateTable.kt` is codegen-generated and the column was not in the kUML model.
// That objection does not apply to a brand-new entity: `active_participant_key` is modelled here from
// the start, so no drift between the model and the hand-maintained Exposed table can occur. See
// `EventStore`/`EventPolicy.activeParticipantKey` for how it is computed and maintained -- only
// `EventStore` ever writes it.
//
// **Why no `audit_log_entry` coverage** -- same posture `38-crm.kuml.kts`'s own file header takes:
// `event`/`event_registration` are ordinary master data and a fachlich workflow state machine, not
// the GoBD hash-chained financial ledger. The one genuinely money-relevant fact here --
// `event_registration.fee_amount`, a frozen snapshot of `event.fee_amount` at registration time --
// is protected differently: `EventPolicy` forbids editing `event.fee_amount` once any non-CANCELLED/
// EXPIRED registration exists, so the snapshot can never silently diverge from what was actually
// charged, and the payment itself is separately, fully audited via `payment_transaction`/
// `journal_entry` (`EventFeePostingBridge`) the moment money actually moves.
//
// **A participation fee is a Leistungsentgelt, not a donation -- and this system does not verify
// that boundary.** `EVENT_FEE` intentionally bypasses `PartyDonationComplianceCalculator` (no
// `donor_category`, no §25 PartG duty check, no anonymity threshold) -- correct for a fee that
// roughly covers the event's own cost. If a fee is set materially ABOVE that cost, the excess is, by
// prevailing legal opinion, a disguised party donation -- a distinction this system cannot and does
// not detect. Flagged here and in the treasurer-facing UI; see the design-team plan's open question
// OF-2 for the full reasoning. Get this reviewed by counsel before relying on it.
//
// Cross-domain stub: minimal id-only Member (owned by 00-foundation.kuml.kts), same single-file-
// evaluation pattern every later domain file's own header documents (most recently
// 38-crm.kuml.kts's own Member/ExternalDonor stubs) -- purely so `UmlToErmTransformer` can resolve
// this file's `event.created_by`/`event_registration.member_id` FKs within this file's own
// evaluation.
//
// **Welle V1.4.3.4 "Raumverwaltung für Veranstaltungen" addendum** (`V36__event_rooms.sql`) adds
// exactly one column here: `event.roomId`, nullable FK -> `event_room` (owned by
// `49-event-room.kuml.kts`, which introduces that table). Same "FK set where the referencing
// column lives, not where the target table lives" convention `01-contribution.kuml.kts`'s own
// `sepaMandateId`/`33-payments.kuml.kts` addendum already establishes. A new `EventRoom`
// cross-domain stub (id-only, same pattern as the Member stub above) exists purely so
// `UmlToErmTransformer` can resolve this FK within THIS file's own single-file evaluation --
// `event_room` itself is owned by `49-event-room.kuml.kts`. Overlap/collision-checking for the
// assignment is NOT modelled here (no DB constraint exists for it either) -- see that file's own
// header and `network.lapis.cloud.server.events.EventRoomCollisionGuard`.
//
// **Welle "Veranstaltungs-Titelbild" (Event Cover Image) addendum** (`V54__event_cover_image.sql`)
// adds exactly one column here: `event.coverImageId`, nullable, no FK -- it references a file
// (`<uuid>.jpg|.png` under `network.lapis.cloud.server.events.EventCoverStorage`'s storage root),
// not a row in another table, so there is no cross-domain stub to resolve here, unlike `roomId`
// above. No new column on `event_registration`, no CHECK constraint, no audit-log coverage (see
// "Why no audit_log_entry coverage" below -- setting/removing a cover image is the same
// unaudited category as `updateEvent` itself). See `network.lapis.cloud.server.events
// .EventCoverImageProcessor`/`EventCoverStorage`/`EventCoverPolicy` and `network.lapis.cloud
// .server.routes.EventCoverRoutes` for the upload/processing/serving pipeline.
//
// Cross-field CHECK constraints (identity XOR, active-key/status consistency, the three-way payer-
// identity CHECK on `payment_checkout_session`) are SQL-only, not modelled here -- same posture every
// later domain file's header documents (most recently `38-crm.kuml.kts`'s own "Cross-field CHECK
// constraints are SQL-only" section); the erm-to-exposed codegen has no typed representation for a
// multi-column CHECK. `V18__events.sql` carries the actual constraints.
//
// `payment_checkout_session.eventRegistrationId` (the third payer identity, alongside member/
// external_donor) and `organization_settings.eventIncomeAccountId`/`eventIncomeSphere` are modelled
// as addenda in `33-payments.kuml.kts`/`11-organization-settings.kuml.kts` respectively -- those
// files own those tables, not this one; see their own file header addenda.
//
// **Welle V1.4.3.2 "Veranstaltungen: Ticketing/QR-Codes" addendum** (`V19__event_tickets.sql`) --
// four new `event_registration` attributes below.
//
// **Why `ticketCodeSha256`, not `ticketCode` in the clear.** Every other bearer credential in this
// repo (`SessionTokens.hash`, `ApiKeyTable.tokenHash`, this very table's own `cancelTokenSha256`) is
// stored exclusively as a SHA-256 hash and handed to the holder exactly once -- a QR/ticket code that
// a door scanner checks against the database is architecturally the same kind of secret and follows
// the same rule. The raw 120-bit code is generated in `EventTicketPolicy`, embedded once into a
// mailed link/QR image, and never written to any column. Re-issuing a ticket (`issueOwnTicket`)
// overwrites this column and therefore ROTATES the credential -- any previously printed/saved QR
// stops working the moment a new one is issued. See `EventStore.issueTicketIfConfirmed`.
//
// **Why no `audit_log_entry` for the check-in itself.** Consistent with this file's existing "Why no
// audit_log_entry coverage" section above: `checkedInAt`/`checkedInBy` on the row ARE the
// nachvollziehbarkeit trail for who let this person in and when -- a GoBD-grade hash-chained ledger
// entry is reserved for money movements (`payment_transaction`/`journal_entry`), and a door check-in
// moves no money.
//
// **Why check-in does NOT go through `EventCapacityGuard`.** `EventCapacityGuard`'s own KDoc
// documents itself as "the only permitted entry point into CAPACITY-CHANGING operations" (seat
// counting, waitlist promotion + its mail side effects). Checking a ticket in changes neither the
// confirmed-seat count nor the waitlist -- the seat was already held the moment the registration
// became CONFIRMED. Routing check-in through the guard would trigger a waitlist sweep (and its mail
// dispatch) on every door scan for no reason. `EventStore.checkInIfNotCheckedIn` is therefore its own
// guarded, atomic `UPDATE ... WHERE checked_in_at IS NULL AND status = 'CONFIRMED'` -- see that
// function's own KDoc.
//
// **Why 16 characters (80 bits), not the originally-planned 24.** See
// `network.lapis.cloud.shared.domain.EventTicketCode` KDoc "Why 16 characters" for the entropy/
// threat-model reasoning, and `V19__event_tickets.sql`'s own header for why this decision lives in
// Kotlin, not SQL.
//
// **Why the public ticket page (`GET /veranstaltung/{slug}/ticket`) is server-rendered, not
// KVision.** The ticket holder has no account and is never asked to create one -- the entire
// registration flow already runs through `EventPublicRoutes`/`EventPublicHtml` as a classic
// server-rendered `<form>` (see this file's own "unauthenticated public registration path"
// reference above), for exactly the same reason: a KVision screen requires the KVision SPA bundle
// and, in practice, a session -- neither of which an anonymous ticket holder (or a guest
// registrant who was never a member to begin with) ever has.
//
// **Why the ticket PDF is never attached to a mail.** `MailDispatcher.enqueue` has no attachment
// parameter (see its own KDoc) and adding one is out of scope for this wave -- every ticket mail
// therefore carries a LINK to the ticket page, and the PDF itself is one button on that page
// (`GET .../ticket.pdf?code=...`), not a mail attachment.
//
// **Bewusst aufgeschoben, eigene Wellen mit eigenem Security-Loop:** eine Helfer-Rolle bzw. ein
// eigener Helfer-Türlink (heute check-in ausschliesslich BOARD/ADMIN); Offline-Check-in mit
// Nachsynchronisierung (ein Verbindungsverlust am Einlass zeigt heute nur einen Hinweistext, siehe
// `EventCheckInScreen`); Ticketübertragung/Namensänderung; Sitzplatzvergabe; Schichtplanung.
// Catering/Raumverwaltung/Rechnungsstellung an Externe sind inzwischen eigene Wellen (V1.4.3.4/
// V1.4.3.5/V1.4.3.6, siehe die beiden Addenda unten). Ebenfalls bewusst NICHT Teil dieser Welle:
// ein Check-in-Formular AUF der öffentlichen Ticketseite selbst -- das Türpersonal nutzt
// stattdessen den eigenen, authentifizierten `EventCheckInScreen` (Gästeliste + Codefeld), was die
// Notwendigkeit einer Session-Auflösung auf einer ansonsten vollständig anonymen Seite entfällt.
//
// **Welle V1.4.3.6 "Externe Rechnungsstellung für Veranstaltungen" addendum** (`V38__event_invoice
// .sql`) adds seven new `event_registration` columns: a billing address (`billingStreet`/
// `billingPostalCode`/`billingCity`/`billingCountry`, all nullable -- filled in only when an
// invoice is actually issued) and a nullable FK -> `open_item` (owned by `48-open-item.kuml.kts`,
// Welle V1.4.15) plus `invoiceIssuedAt`/`invoiceIssuedBy`. **No new booking logic** -- this is a
// small orchestrating bridge ("Admin stellt Rechnung statt Stripe-Zahlung"), not a new ledger
// entity: `network.lapis.cloud.server.rpc.EventService.issueEventInvoice` calls straight into the
// EXISTING `OpenItemPostingBridge.postItemCreation`/debtor open-item machinery, the same one
// `OpenItemService.createOpenItem` uses for every other receivable in this codebase. A new
// `OpenItem` cross-domain stub (id-only, same pattern as the Member/EventRoom stubs above) exists
// purely so `UmlToErmTransformer` can resolve this FK within THIS file's own single-file
// evaluation -- `open_item` itself is owned by `48-open-item.kuml.kts`. `open_item_id`/
// `invoice_issued_at` are set together or not at all (SQL-only CHECK
// `chk_event_registration_invoice_consistency`, not modelled here -- same "cross-field CHECK
// constraints are SQL-only" posture this file's own header already documents).
//
// **Welle V1.9.35 "Erstattungsvermerk" addendum** (`V66__event_refund_marking.sql`) adds two nullable
// `event_registration` columns, `refundMarkedAt`/`refundMarkedBy` (FK -> `member`): the board
// records that a refund of a paid-but-withdrawn registration was paid OUTSIDE Lapis Cloud. **No
// money flow, no booking.** The CHECKs (both set or neither; a marker only on CANCELLED/EXPIRED)
// are SQL-only, like V38's. The marking is audited as PAYMENT_TRANSACTION/UPDATE with the
// value-free marker EVENT_REFUND_MARKED.
//
// **Welle V1.4.37 "Wiederkehrende Veranstaltungen, Folgewelle (Rest)" addendum**
// (`V56__event_series.sql`) adds ONE new table, `event_series` (the recurrence rule + its
// timezone/duration template, one row per series), and THREE new `event` columns: `seriesId`
// (nullable FK -> `event_series` -- an instance belonging to a series), `seriesOriginalStart`
// (nullable, the RECURRENCE-ID-equivalent wall-clock moment this instance was originally
// materialized at) and `seriesDetached` (whether this specific instance was edited independently
// of the series, see `network.lapis.cloud.server.events.series.EventSeriesScopeEngine`, a later
// wave). `event_series.rrule` is a normalized `RecurrenceRuleBuilder.build` string
// (`VARCHAR(255)`, see `network.lapis.cloud.shared.domain.RecurrenceRuleInput` -- never a raw
// client-supplied string, see `EventSeriesLimits.RRULE_MAX_LENGTH`).
//
// **Why `event_series.splitFromSeriesId` carries no `fkEntity`.** It is genuinely
// self-referential -- `UmlToErmTransformer` explicitly skips self-referential UML associations
// (same treatment `document_folder.parentFolderId` already establishes, `02-document.kuml.kts`
// file header/`05-governance.kuml.kts` `L`-column addendum), so this is modelled as a plain
// nullable `UUID` attribute, not an association. The actual FK exists only in SQL
// (`V56__event_series.sql`), matching the hand-written `EventSeriesTable.splitFromSeriesId`
// (`uuid("split_from_series_id").nullable()`, no `.references()`).
//
// **Why no `audit_log_entry` coverage for `event_series`.** Same posture this file's own "Why no
// audit_log_entry coverage" section already establishes for `event`/`event_registration` -- a
// recurring series is ordinary master data (a schedule template), not a GoBD-relevant financial
// fact.
//
// **Why no `event_series_exdate` table.** A materialized-then-removed occurrence within the
// CURRENT rule cannot occur under the scope-engine's own rules (a later wave) -- a wegfall always
// lies either outside the new rule or behind a split's own `UNTIL`, so EXDATE is always
// recomputable at render time by re-expanding the rule and diffing against the persisted
// `event.seriesOriginalStart` rows. See `network.lapis.cloud.server.events.series
// .RecurrenceExpander` KDoc and `docs/architecture/event-series.adoc` for the render-side detail.
//
// **Welle V1.9.82 "Veranstaltungs-Feed, Archiv und Import" addendum** (`V81__event_public_feed_and_import.sql`) adds four `event`
// columns and one index: `summary` (<= 300 chars, public teaser), `coverImageAlt` (<= 500 chars, alt text of the cover image),
// `onlineUrlPublic` (Boolean, default false -- the online link is public only after an explicit opt-in) and `imported` (Boolean, default
// false -- TRUE only for events created by `EventImporter`). `idx_event_public_archive (status, visibility, ends_at, id)` is a plain
// composite index, not the partial index the design sketched, because H2 cannot build partial indexes. Import and (only for imported
// events) their creation are audited via `AuditEntityType.EVENT`/`EVENT_IMPORT`; ordinary create/publish stays unaudited.
// **Welle V1.9.113 "Online-Teilnahme an Veranstaltungen" addendum** (`V93__event_online_participation.sql`) adds two `event` columns:
// `onlineKind` (how the event takes place online, enum below -- an existing `onlineUrl` is backfilled to EXTERNAL_LINK) and
// `encounterSpaceId` (nullable, set exactly for LAPIS_ENCOUNTER). The FK to `encounter_space` is SQL-only with no model stub, the
// `seriesId` precedent -- it keeps this file's entity set unchanged (EventSeriesSchemaDriftTest/EventRoomSchemaDriftTest pin it). The
// conference an event creates on the first join is its own entity in `67-event-online.kuml.kts`.
// **Welle V1.9.156 "Aufzeichnung in Veranstaltungsräumen" addendum** (`V110__event_capture.sql`) adds one `event` column: `captureAllowed`
// (Boolean, default false -- the release of recording / live streaming of this event's room; frozen while the room is active). The proof of
// acknowledgment is its own entity in `73-event-capture.kuml.kts`.
// **Welle V1.9.227 "Sitzung in der Videokonferenz" addendum** (`V123__event_meeting_link.sql`) adds one `event` column: `meetingId` (nullable,
// the optional 1:1 link to the governance `meeting` the event announces). The unique index is a plain one (NULLs never collide); the FK
// (`ON DELETE SET NULL`) is SQL-only, the `seriesId` precedent. Written ONLY by `network.lapis.cloud.server.governance.meetingevent`.
// **Welle V1.9.342 "Uebersetzung oeffentlicher Inhalte" addendum** (`V177__content_translation.sql`) adds three `event` columns:
// `translationConsent` (Boolean, default false -- the author's consent to a machine translation of this event's public text),
// `translationConsentBy`/`translationConsentAt` (the last decision, grant or revoke; both NOT NULL while the consent is true, CHECK
// chk_event_translation_consent, SQL-only). Written ONLY by `network.lapis.cloud.server.translation.EventTranslationConsent`.
//
// **Welle V1.9.356 addendum** (`V183__event_series_extensions.sql`) adds ONE table, `event_series_extra_date` (composite key
// series_id + local_start): single additional dates of a series (RDATE). No personal data. FK ON DELETE CASCADE is SQL-only. The Exposed
// object is hand-maintained, like EventSeriesTable.
//
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "Events") {
    applyProfile(ermMappingProfile)

    // Foundation-owned stub -- id-only, mirrors every other domain file's own Member stub. Resolves
    // event.created_by/event_registration.member_id's «Column».fkEntity overrides within this file's
    // own single-file evaluation.
    val member = classOf(name = "Member") {
        stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // 49-event-room.kuml.kts-owned stub -- id-only. Resolves event.roomId's FK target within this
    // file's own single-file evaluation (Welle V1.4.3.4 addendum, see file header).
    val eventRoom = classOf(name = "EventRoom") {
        stereotype("Entity") { "tableName" to "event_room"; "kotlinObjectName" to "EventRoomTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // 48-open-item.kuml.kts-owned stub -- id-only. Resolves event_registration.openItemId's FK
    // target within this file's own single-file evaluation (Welle V1.4.3.6 addendum, see file
    // header).
    val openItem = classOf(name = "OpenItem") {
        stereotype("Entity") { "tableName" to "open_item"; "kotlinObjectName" to "OpenItemTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // Longest literal PUBLISHED (9) -> VARCHAR(9). Literal order matches
    // network.lapis.cloud.shared.domain.EventStatus.
    val eventStatus = enumOf(name = "EventStatus") {
        literal(name = "DRAFT")
        literal(name = "PUBLISHED")
        literal(name = "CANCELLED")
    }

    // Longest literal MEMBERS_ONLY (12) -> VARCHAR(12). Literal order matches
    // network.lapis.cloud.shared.domain.EventVisibility.
    val eventVisibility = enumOf(name = "EventVisibility") {
        literal(name = "MEMBERS_ONLY")
        literal(name = "PUBLIC")
    }

    // Longest literal PENDING_PAYMENT (15) -> VARCHAR(15). Literal order matches
    // network.lapis.cloud.shared.domain.EventRegistrationStatus.
    val eventRegistrationStatus = enumOf(name = "EventRegistrationStatus") {
        literal(name = "PENDING_PAYMENT")
        literal(name = "CONFIRMED")
        literal(name = "WAITLISTED")
        literal(name = "CANCELLED")
        literal(name = "EXPIRED")
    }

    // V1.9.113 addendum. Longest literal is 16 characters; the column is deliberately VARCHAR(32) (room for future kinds).
    // Literal order matches network.lapis.cloud.shared.domain.EventOnlineKind.
    val eventOnlineKind = enumOf(name = "EventOnlineKind") {
        literal(name = "NONE")
        literal(name = "EXTERNAL_LINK")
        literal(name = "LAPIS_CONFERENCE")
        literal(name = "LAPIS_ENCOUNTER")
    }

    // Welle V1.4.37 addendum (see file header). One row per recurring series -- the rule +
    // timezone/duration template that `EventSeriesMaterializer` (a later wave) expands into
    // individual `event` rows.
    val eventSeries = classOf(name = "EventSeries") {
        stereotype("Entity") { "tableName" to "event_series"; "kotlinObjectName" to "EventSeriesTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // Normalized RecurrenceRuleBuilder.build output -- never a raw client string, see file
        // header addendum.
        attribute(name = "rrule", type = "String") {
            stereotype("Column") { "columnName" to "rrule"; "sqlType" to "VARCHAR(255)" }
        }
        // Wall-clock time in `timezone`, NOT UTC -- the first occurrence's start.
        attribute(name = "dtstart", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "dtstart" }
        }
        // Single supported value for this wave (EventSeriesLimits.SUPPORTED_TIMEZONES) -- see the
        // implementation plan's open question F1 for the JVM-default-zone follow-up this
        // whitelist is a placeholder for.
        attribute(name = "timezone", type = "String") {
            stereotype("Column") { "columnName" to "timezone"; "sqlType" to "VARCHAR(64)" }
        }
        attribute(name = "durationMinutes", type = "Int") {
            stereotype("Column") { "columnName" to "duration_minutes" }
        }
        // Self-referential -- see file header addendum for why this carries no `fkEntity`
        // (matches document_folder.parentFolderId's established treatment).
        attribute(name = "splitFromSeriesId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "split_from_series_id" }
        }
        attribute(name = "createdBy", type = "UUID") {
            stereotype("Column") { "columnName" to "created_by"; "fkEntity" to "Member" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
    }

    val eventSeriesExtraDate = classOf(name = "EventSeriesExtraDate") {
        stereotype("Entity") { "tableName" to "event_series_extra_date"; "kotlinObjectName" to "EventSeriesExtraDateTable" }

        // Composite primary key (series_id, local_start).
        attribute(name = "seriesId", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "series_id"; "fkEntity" to "EventSeries" }
        }
        // Wall-clock time in the series' time zone, like event_series.dtstart.
        attribute(name = "localStart", type = "LocalDateTime") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "local_start" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
    }

    val event = classOf(name = "Event") {
        stereotype("Entity") { "tableName" to "event"; "kotlinObjectName" to "EventTable" }
        stereotype("Index") { "columns" to listOf("slug"); "name" to "uq_event_slug"; "unique" to true }
        stereotype("Index") { "columns" to listOf("meeting_id"); "name" to "ux_event_meeting_id"; "unique" to true }
        stereotype("Index") { "columns" to listOf("status", "starts_at"); "name" to "idx_event_status_starts_at" }
        stereotype("Index") {
            "columns" to listOf("series_id", "series_original_start")
            "name" to "uq_event_series_occurrence"
            "unique" to true
        }
        stereotype("Index") { "columns" to listOf("series_id", "starts_at"); "name" to "idx_event_series_starts" }
        stereotype("Index") {
            "columns" to listOf("status", "visibility", "ends_at", "id")
            "name" to "idx_event_public_archive"
        }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "slug", type = "String") {
            stereotype("Column") { "columnName" to "slug"; "sqlType" to "VARCHAR(120)" }
        }
        attribute(name = "title", type = "String") {
            stereotype("Column") { "columnName" to "title"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "description", type = "String") {
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(8000)" }
        }
        // At least one of locationText/onlineUrl is required (CHECK, SQL-only, see file header) --
        // hybrid (both) is allowed.
        attribute(name = "locationText", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "location_text"; "sqlType" to "VARCHAR(500)" }
        }
        attribute(name = "onlineUrl", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "online_url"; "sqlType" to "VARCHAR(2048)" }
        }
        attribute(name = "startsAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "starts_at" }
        }
        attribute(name = "endsAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "ends_at" }
        }
        // NULL = unbounded capacity.
        attribute(name = "capacity", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "capacity" }
        }
        attribute(name = "feeAmount", type = "BigDecimal") {
            defaultValue = "0"
            stereotype("Column") { "columnName" to "fee_amount"; "sqlType" to "DECIMAL(12,2)" }
        }
        attribute(name = "feeCurrency", type = "String") {
            defaultValue = "EUR"
            stereotype("Column") { "columnName" to "fee_currency"; "sqlType" to "VARCHAR(3)" }
        }
        attribute(name = "status", type = eventStatus) {
            stereotype("Column") { "columnName" to "status"; "enumType" to "network.lapis.cloud.shared.domain.EventStatus" }
        }
        attribute(name = "visibility", type = eventVisibility) {
            stereotype("Column") { "columnName" to "visibility"; "enumType" to "network.lapis.cloud.shared.domain.EventVisibility" }
        }
        attribute(name = "registrationClosesAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "registration_closes_at" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
        attribute(name = "createdBy", type = "UUID") {
            stereotype("Column") { "columnName" to "created_by"; "fkEntity" to "Member" }
        }
        attribute(name = "cancelledAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "cancelled_at" }
        }
        // V1.4.3.4 addendum (see file header). Nullable FK -> event_room -- not every event has a
        // room assigned. Overlap-checked serverside, not by a DB constraint (see EventRoom stub
        // comment above).
        attribute(name = "roomId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "room_id"; "fkEntity" to "EventRoom" }
        }
        // "Veranstaltungs-Titelbild" (Event Cover Image) addendum (see file header). No FK: the
        // UUID references a file (<uuid>.jpg|.png in the event-cover storage, see
        // network.lapis.cloud.server.events.EventCoverStorage), not a row in another table -- same
        // "not every FK-shaped id needs an fkEntity" posture roomId's own stub comment implies is
        // the exception, not the rule, here made explicit: no `fkEntity` stereotype key at all.
        attribute(name = "coverImageId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "cover_image_id" }
        }
        // V1.4.37 addendum (see file header). Nullable FK -> event_series -- not every event
        // belongs to a series.
        attribute(name = "seriesId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "series_id"; "fkEntity" to "EventSeries" }
        }
        // Set together with seriesId, or not at all (chk_event_series_pair, SQL-only -- see file
        // header). The RECURRENCE-ID-equivalent wall-clock moment this instance was originally
        // materialized at.
        attribute(name = "seriesOriginalStart", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "series_original_start" }
        }
        // TRUE only once this specific instance was edited independently of its series (see
        // EventSeriesScopeEngine, a later wave). Can only be TRUE when seriesId is set
        // (chk_event_series_detached, SQL-only).
        attribute(name = "seriesDetached", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "series_detached" }
        }
        // V1.9.82 addendum (see file header). Public teaser text for the events feed.
        attribute(name = "summary", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "summary"; "sqlType" to "VARCHAR(300)" }
        }
        // V1.9.82 addendum. Alt text of the cover image (public).
        attribute(name = "coverImageAlt", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "cover_image_alt"; "sqlType" to "VARCHAR(500)" }
        }
        // V1.9.82 addendum. The online link is public (page + feed) only when this is explicitly TRUE.
        attribute(name = "onlineUrlPublic", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "online_url_public" }
        }
        // V1.9.82 addendum. TRUE only for events created by EventImporter; never changeable via updateEvent.
        attribute(name = "imported", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "imported" }
        }
        // V1.9.113 addendum (see file header). NONE unless an online way of taking part exists.
        attribute(name = "onlineKind", type = eventOnlineKind) {
            defaultValue = "NONE"
            stereotype("Column") {
                "columnName" to "online_kind"
                "sqlType" to "VARCHAR(32)"
                "enumType" to "network.lapis.cloud.shared.domain.EventOnlineKind"
            }
        }
        // V1.9.113 addendum. Set exactly when onlineKind = LAPIS_ENCOUNTER (chk_event_online_shape, SQL-only). FK -> encounter_space is
        // SQL-only (no stub, the seriesId precedent).
        attribute(name = "encounterSpaceId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "encounter_space_id" }
        }
        // V1.9.156 addendum (see file header). The release of recording / live streaming; changed only by IEventService.setEventCaptureAllowed.
        attribute(name = "captureAllowed", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "capture_allowed" }
        }
        // V1.9.227 addendum (see file header). FK to meeting is SQL-only (ON DELETE SET NULL); written only by MeetingEventLinkStore.
        attribute(name = "meetingId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "meeting_id" }
        }
        // V1.9.342 addendum (see file header). Written only by EventTranslationConsent.
        attribute(name = "translationConsent", type = "Boolean") {
            defaultValue = "false"
            stereotype("Column") { "columnName" to "translation_consent" }
        }
        attribute(name = "translationConsentBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "translation_consent_by"; "fkEntity" to "Member" }
        }
        attribute(name = "translationConsentAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "translation_consent_at" }
        }
    }

    val eventRegistration = classOf(name = "EventRegistration") {
        stereotype("Entity") { "tableName" to "event_registration"; "kotlinObjectName" to "EventRegistrationTable" }
        stereotype("Index") {
            "columns" to listOf("event_id", "active_participant_key")
            "name" to "uq_event_registration_active_participant"
            "unique" to true
        }
        stereotype("Index") { "columns" to listOf("event_id", "status"); "name" to "idx_event_registration_event_status" }
        stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_event_registration_member" }
        stereotype("Index") { "columns" to listOf("event_id", "waitlist_position"); "name" to "idx_event_registration_waitlist" }
        stereotype("Index") {
            "columns" to listOf("ticket_code_sha256")
            "name" to "uq_event_registration_ticket_code"
            "unique" to true
        }
        stereotype("Index") { "columns" to listOf("event_id", "checked_in_at"); "name" to "idx_event_registration_checked_in" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "eventId", type = "UUID") {
            stereotype("Column") { "columnName" to "event_id"; "fkEntity" to "Event" }
        }
        // Exactly one of memberId/(guestName+guestEmail) is set (CHECK, SQL-only, see file header).
        attribute(name = "memberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "guestName", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "guest_name"; "sqlType" to "VARCHAR(300)" }
        }
        // Server-side lowercase-normalized (see EventPolicy.normalizeGuestEmail, same idiom
        // CrmContactPolicy.normalizeEmail already establishes).
        attribute(name = "guestEmail", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "guest_email"; "sqlType" to "VARCHAR(320)" }
        }
        // See file header "active_participant_key" -- NULL exactly when status is CANCELLED/EXPIRED.
        attribute(name = "activeParticipantKey", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "active_participant_key"; "sqlType" to "VARCHAR(320)" }
        }
        attribute(name = "status", type = eventRegistrationStatus) {
            stereotype("Column") {
                "columnName" to "status"
                "enumType" to "network.lapis.cloud.shared.domain.EventRegistrationStatus"
            }
        }
        // Snapshot of event.feeAmount at the moment this registration was created -- see file header
        // "Why no audit_log_entry coverage" for why a snapshot (not a live re-read) is the correct
        // shape here.
        attribute(name = "feeAmount", type = "BigDecimal") {
            stereotype("Column") { "columnName" to "fee_amount"; "sqlType" to "DECIMAL(12,2)" }
        }
        // Set for PENDING_PAYMENT only (CHECK, SQL-only) -- the lazily-checked hold expiry, see
        // EventCapacityGuard/EventWaitlist KDoc ("this codebase has no scheduler").
        attribute(name = "holdExpiresAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "hold_expires_at" }
        }
        attribute(name = "waitlistPosition", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "waitlist_position" }
        }
        // SHA-256 hex of the cancellation token -- the raw token is NEVER persisted, only handed to
        // the registrant once (mail/redirect). See EventRegistrationSubmission KDoc.
        attribute(name = "cancelTokenSha256", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "cancel_token_sha256"; "sqlType" to "VARCHAR(64)" }
        }
        attribute(name = "registeredAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "registered_at" }
        }
        attribute(name = "confirmedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "confirmed_at" }
        }
        attribute(name = "cancelledAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "cancelled_at" }
        }
        // Set when this row is offered a waitlist seat (status flips back to PENDING_PAYMENT) --
        // the anchor for the 48h waitlist-offer window, see EventWaitlist KDoc.
        attribute(name = "waitlistOfferedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "waitlist_offered_at" }
        }
        // SHA-256 hex of the ticket code -- the raw code is NEVER persisted, only issued once
        // (mail/QR). Global unique index above; see file header addendum for the rotation rule.
        attribute(name = "ticketCodeSha256", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "ticket_code_sha256"; "sqlType" to "VARCHAR(64)" }
        }
        attribute(name = "ticketIssuedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "ticket_issued_at" }
        }
        attribute(name = "checkedInAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "checked_in_at" }
        }
        attribute(name = "checkedInBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "checked_in_by"; "fkEntity" to "Member" }
        }
        // V1.4.3.6 addendum (see file header). Billing address, filled in only when an invoice is
        // actually issued -- deliberately separate from any member's own postal address (a guest
        // may have none, and a member's invoice address may differ from their membership address).
        attribute(name = "billingStreet", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "billing_street"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "billingPostalCode", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "billing_postal_code"; "sqlType" to "VARCHAR(20)" }
        }
        attribute(name = "billingCity", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "billing_city"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "billingCountry", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "billing_country"; "sqlType" to "VARCHAR(100)" }
        }
        // Set together with invoiceIssuedAt, or not at all (chk_event_registration_invoice_
        // consistency, SQL-only -- see file header).
        attribute(name = "openItemId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "open_item_id"; "fkEntity" to "OpenItem" }
        }
        attribute(name = "invoiceIssuedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "invoice_issued_at" }
        }
        attribute(name = "invoiceIssuedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "invoice_issued_by"; "fkEntity" to "Member" }
        }
        // V1.9.35 refund marker -- both set or neither (chk_event_registration_refund_marked_pair, SQL-only).
        attribute(name = "refundMarkedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "refund_marked_at" }
        }
        attribute(name = "refundMarkedBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "refund_marked_by"; "fkEntity" to "Member" }
        }
        // V1.9.204 optional message of the registrant to the organisers (V117, immutable after insert).
        attribute(name = "message", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "message"; "sqlType" to "VARCHAR(500)" }
        }
        // V1.9.261 canonical embed allowlist origin of a JSON-embed guest registration (V137, audit trail, never exposed to clients).
        attribute(name = "embedOrigin", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "embed_origin"; "sqlType" to "VARCHAR(255)" }
        }
    }
}
