// Accounting domain (SKR42, V0.3.1, swapped from SKR49 in V0.3.1.1 -- see that wave's research
// notes) — ledger_account/journal_entry/posting, the double-entry bookkeeping core for the
// Gemeinnützigkeit accounting stack. Generated into V1__baseline.sql alongside every other domain
// (see 87563ff, which replaced the per-domain hand-written migrations with one generated
// baseline).
//
// SKR42 (DATEV's current Kontenrahmen for Vereine/Stiftungen/gGmbHs, based on SKR04; it replaced
// SKR49, which DATEV has maintained no further since 01.01.2025) uses a five-digit account number
// whose first digit is the Kontenklasse (0-9). Unlike SKR49, SKR42 deliberately does *not*
// pre-partition the four Gemeinnützigkeit spheres into account-number ranges, and the
// Kontenklassen do not separate income from expense the way a naive reading might suggest: class 4
// holds *all* Erträge/Umsatzerlöse across all four spheres (e.g. 4000 Mitgliedsbeiträge, 4045
// Spenden, 4200/4201 Erlöse/Eintrittsgelder), class 5 is itself an *expense* class (Wareneingang /
// Aufwendungen für Roh-, Hilfs- und Betriebsstoffe, e.g. 5000/5200 Wareneingang), class 6 covers
// the remaining operating expenses (e.g. 6000 Löhne und Gehälter, 6310 Miete), and class 7 is the
// Finanzergebnis (e.g. 7110 Zinserträge, 7300 Zinsaufwand) -- covering both income and expense
// sub-accounts. None of classes 4-7 are sphere-partitioned; the same account can be booked to any
// of the four spheres. Sphere is assigned per booking via a cost center (DATEV KOST1: 1 = ideeller
// Bereich, 2 = Vermögensverwaltung, 3 = Zweckbetrieb, 4 = wirtschaftlicher Geschäftsbetrieb; DATEV
// itself additionally defines 9 = Sammelposten, which this model deliberately does NOT offer -- see
// the dedicated comment ahead of the `posting` classOf below), *not* derived from `account_class`.
// `account_class` (Int, 0-9) remains a reporting/grouping field only; the real per-posting
// cost-center/sphere attribute is `posting.sphere` (V0.3.3, mandatory NOT NULL) -- see below.
// (DATEV KOST1 is that sphere. DATEV KOST2 -- an open-ended, user-created project/campaign
// classification, unrelated to KOST1/sphere -- is the V0.3.6 `CostCenter` entity, see below.)
//
// This is the versioned source-of-truth *model* for the schema shape (ADR-0016), verified against
// both the real Flyway-migrated H2 schema and the generated Exposed Table objects
// (network.lapis.cloud.server.db.generated.{LedgerAccount,JournalEntry,Posting}Table.kt) by
// AccountingSchemaDriftTest. The generated `db/generated/*.kt` files ARE the compiled/imported-by-
// N-files source since 4756e69 ("swap production persistence to kUML-generated Exposed tables") --
// this model is the versioned source of truth for schema *shape*, not a verification-only artifact
// pointing at a hand-written Table object (that framing is stale; it belonged to the pre-4756e69
// era and must not be copied into new domain files).
//
// Naming collision avoided on purpose: `Account`/`account`/`AccountTable` are already taken by the
// foundation domain's user-login account (00-foundation.kuml.kts: Account/AccountRole
// MEMBER/BOARD/TREASURER/ADMIN). The accounting "Konto" is therefore named `LedgerAccount` /
// `ledger_account` / `LedgerAccountTable` throughout -- and the service class is
// `AccountingService`, not `AccountService`.
//
// Cross-domain stub: minimal id-only Member (foundation-owned), same pattern as every prior
// domain's own Member stub -- purely so UmlToErmTransformer can resolve journal_entry.created_by's
// association target within this single-file evaluation.
//
// FK-column-naming-mismatch fallback (same gap class already discovered in every prior domain --
// association-derived default name snake_case(singular(targetClass))+"_id" doesn't match the real
// column name), modelled as a plain «Column» UUID attribute instead of a UML association:
// - journal_entry.created_by -> member (id), NOT NULL: default would be "member_id" (mirrors
//   election.opened_by / systemic_consensus.opened_by).
// Its real FK existence/target/nullability is still independently pinned via
// AccountingSchemaDriftTest's information_schema introspection against the real migrated schema.
//
// FKs that DO match the association-derived default and are modelled as real UML associations:
// posting.journal_entry_id -> journal_entry (id), posting.ledger_account_id -> ledger_account (id).
// Neither entity has more than one competing FK to the same target, so the
// first-declared-association-claims-the-bare-default mechanism never causes a collision problem
// here.
//
// Reserved-SQL-keyword pitfalls avoided (DDL is unquoted, postgres dialect; "value"/"date" are
// reserved -- same gap class as 09-systemic-consensus.kuml.kts's "value" -> "resistance_value" and
// election's own dedicated attribute names): journal_entry.entryDate is mapped to column
// "entry_date", NOT "date"; journal_entry.voucherReference is mapped to column
// "voucher_reference", NOT "reference" (also reserved). "description"/"name"/"type"/"status"/
// "amount"/"side"/"position" are all safe in postgres and used as-is.
//
// ledger_account.account_number's UNIQUE constraint: Exposed's association-to-FK/«Column» plumbing
// only expresses single-column `unique` on plain, non-association attributes -- and this IS a
// plain attribute (no association involved), so the more direct route would be
// «Column».unique -- but for consistency with every other domain's UNIQUE pattern (composite or
// single-column: account.member_id, member.email, contribution's composite, election's composite
// uniques) this is pinned via a class-level «Index» (single-column, unique=true) instead, which
// renders as a named CREATE UNIQUE INDEX rather than an inline column constraint -- semantically
// identical, and keeps every UNIQUE constraint in this codebase discoverable via the same
// «Index» mechanism.
//
// Balance invariant (Σdebit = Σcredit per journal_entry) is NOT modelled here at all -- it is a
// cross-row aggregate, which no CHECK constraint (single-row) nor «Index» can express. It is
// enforced exclusively at the service layer (network.lapis.cloud.server.rpc.AccountingService,
// backed by the pure network.lapis.cloud.server.rpc.JournalEntryBalance helper) inside the same
// transaction that writes journal_entry + its postings, so an unbalanced post rolls back
// atomically. See that helper's KDoc for the BigDecimal-compareTo-not-equals pitfall.
//
// Four-sphere Gemeinnützigkeit separation (V0.3.3, §§ 51-68 AO): posting.sphere is a mandatory
// (NOT NULL) enum column -- see gemeinnuetzigkeitSphere below and the dedicated comment ahead of
// the `posting` classOf. Placement rationale: per-POSTING (not journal_entry, not ledger_account),
// because (a) the file header above already establishes that sphere is NOT derivable from the
// SKR42 account/Kontenklasse -- it is assigned per booking via DATEV KOST1, which is a per-line
// cost center, and (b) a per-line attribute is the only placement that lets a single balanced
// journal entry legitimately record an inter-sphere transfer (Umbuchung): debit line sphere X,
// credit line sphere Y. NOT NULL, no default value at the Kotlin/RPC layer either
// (PostingInput.sphere) -- this is the highest-legal-risk wave in the backlog ("no room for a
// posting to be silently unassigned or defaulted to the wrong sphere"), so the guarantee is
// structural at three layers (Kotlin type / kotlinx.serialization enum decode at the RPC boundary
// / DB NOT NULL+CHECK), not merely a service-layer check like the balance invariant is. This
// deliberately also forces a sphere onto Bestandskonten lines (Kasse/Bank), which are conceptually
// sphere-neutral -- accepted tradeoff, and the four-sphere report only aggregates
// INCOME/EXPENSE-typed accounts, so a cash line's sphere is informational only. No Sammelposten/
// KOST9 "unassigned" literal exists on purpose -- that would be a way to NOT assign, which
// contradicts strict separation; a collective-bucket/Kostenstellen mechanism is later V0.3.6 scope.
// A single journal entry MAY span multiple spheres (no single-sphere-per-entry invariant is
// enforced) -- sphere is per-line, so a cross-sphere Umbuchung is fully transparent because each
// line names its own sphere; inter-sphere transfers are representable this way but are not
// specially validated, tracked, or reported this wave (§58 AO Mittelweitergabe is V0.3.4 scope).
//
// Explicit non-goals for this wave (see 02 Projekte/Lapis Cloud V0.3.md for the full wave plan):
//  - P&L (GuV) / balance sheet (Bilanz) derivation -> V0.3.2. LedgerAccountType is shipped now so
//    that wave can classify normal-balance sides, but no statement is computed here.
//  - §55 AO Mittelverwendungsrechnung (use-of-funds/timely-use tracking) -> V0.3.4.
//  - Not in scope at all this wave: Kostenstellen (-> V0.3.6), fiscal-year close/Saldenvortrag
//    (class 9 carryforward), opening balances beyond the dev seed, USt/VAT handling,
//    Storno/reversal postings (JournalEntryStatus is enum-extensible with e.g. REVERSED later),
//    multi-currency, Beleg/attachment storage, automatic Contribution<->journal reconciliation
//    (seam: a nullable journal_entry.contribution_id later), bank import (MT940/CAMT), DATEV/
//    ELSTER export.
//
// §62 AO Ruecklagen (V0.3.4): ledger_account.reserve_type (nullable enum, see `reserveType` below
// and the dedicated comment ahead of the `ledgerAccount` classOf) is the ONLY schema addition this
// wave makes. Reserves themselves are deliberately NOT a new persisted entity -- they are ordinary
// EQUITY ledger_account rows that funds get transferred into via normal balanced double-entry
// postings (see network.lapis.cloud.shared.domain.UseOfFunds / network.lapis.cloud.server.rpc
// .UseOfFundsCalculator's KDoc for the full §55/§62 AO Mittelverwendungsrechnung derivation, which
// is computed read-only from existing POSTED postings and needs no further schema). This mirrors
// V0.3.2/V0.3.3's "derive a report from the existing journal, add at most one classificatory
// column" pattern rather than introducing a parallel allocation ledger.
//
// Kassenbuch (V0.3.5, GoBD-Vorstufe fuer V0.5): ledger_account.is_cash_register (NOT NULL boolean,
// default FALSE, see `isCashRegister` below and the dedicated comment ahead of the `ledgerAccount`
// classOf) is the ONLY schema addition this wave makes. `accountClass` alone cannot identify a
// physical cash register: SKR42 Kontenklasse 1 ("liquide Mittel") also holds Bank (18000) and
// Forderungen (12000) -- see DevSeedData.kt. The Kassenbuch itself is NOT a new persisted entity --
// it is a derived read-only view (network.lapis.cloud.server.rpc.KassenbuchCalculator) computed
// purely from existing immutable POSTED postings against an is_cash_register account, same
// "derive a report from the journal, add at most one classificatory column" pattern V0.3.4's
// reserve_type addition took. Two GoBD-informed guards are enforced at the service layer
// (AccountingService) at POST time only ("kein Buchen ohne Beleg" for cash postings, and a
// never-negative cash balance) -- full GoBD tamper-evidence (hash-chaining, retention enforcement,
// audit-log infrastructure, TSE/Kassensicherungsverordnung integration) remains out of scope,
// deferred to V0.5.
//
// Kostenstellen-/Projektbuchhaltung (V0.3.6, DATEV KOST2 sense): `CostCenter` (see below) is a
// new, independent, open-ended entity -- unlike the fixed GemeinnuetzigkeitSphere/ReserveType
// enums above, a treasurer creates a new CostCenter per project/campaign/event as needed (e.g.
// "SOMMERFEST-2027"), so it needs its own id/lifecycle (create/deactivate/list), not a fixed
// literal set. See network.lapis.cloud.shared.domain.CostCenterDto/CostCenterInput and
// AccountingService's cost-center methods for the full lifecycle, and
// network.lapis.cloud.server.rpc.FinancialStatementCalculator.costCenterReport for the read-only
// per-cost-center income/expense/result report this wave adds. `posting.cost_center_id` is the
// ONLY schema addition on the existing entities this wave makes -- a nullable FK (unlike the
// mandatory `posting.sphere` above), because most day-to-day postings (membership dues, routine
// bills) have no project/campaign association; only a booking tied to a specific cost center gets
// one. This is the mechanism a later, separate V0.6 wave will attach Crowdfunding/Auktion
// campaigns to -- no crowdfunding/auction-specific logic ships this wave.
//
// §25 PartG Spendenannahmeverbot (V0.5.1, only relevant when organization_settings
// .is_political_party is true -- a plain gemeinnuetziger Verein never runs this check at all, see
// network.lapis.cloud.server.rpc.AccountingService/PartyDonationComplianceCalculator KDoc):
// V0.4.1's `journal_entry.donor_member_id` only supports a donating MEMBER; real-world party
// donations routinely come from non-members, so this wave adds `external_donor` -- a genuine
// persisted, identifiable entity (not a free-text name) so that per-donor-per-calendar-year
// aggregate thresholds (foreign-donation cap, disclosure, prompt-report) can be computed by
// summing that SAME donor's donations across multiple journal entries. `donor_category` (see
// `donorCategory` enum below) is a NEW classification a treasurer explicitly assigns per donation
// (no automatic inference) -- placed on BOTH `external_donor` (the donor's own intrinsic
// classification, picked once at creation) AND `journal_entry` (a SNAPSHOT of the effective
// category at post time: copied from the donor for an external donation, taken from the input for
// a member donation, or ANONYMOUS). The snapshot is deliberate: a `journal_entry` is immutable once
// POSTED, so the historical compliance verdict/report must reflect the category AT post time, not
// the donor's possibly-later-edited classification. `journal_entry.external_donor_id` is a new
// nullable FK -> external_donor, mutually exclusive with `donor_member_id` (member XOR external XOR
// neither/anonymous) -- enforced at the service layer only (AccountingService), the same class of
// cross-row/cross-column invariant as the balance check and the reserveType/isCashRegister
// cross-column rules, not expressible as a single-row CHECK. The whole §25 PartG check (verdict +
// follow-up-duty report) is service-layer-only and gated on organization_settings
// .is_political_party -- a complete no-op for a Verein, see AccountingService KDoc.
//
// DSGVO note: `external_donor` holds PII of a data subject who is NOT a member and therefore has NO
// FK to `member(id)` -- PersonalDataCoverageTest (which only walks member-FK tables) does not flag
// it and no PersonalDataRegistry/allowlist entry is required for the build to stay green. Full
// erasure/export coverage of external donors is deliberately deferred to the later V0.5.4 DSGVO-
// Vollausbau wave -- this is a known, intentional gap for this wave, not an oversight.
// Seit Welle V1.4.2 ("Interessenten-/Sympathisanten-CRM") ist diese Luecke zusaetzlich testgeprueft
// sichtbar gemacht in `PersonalDataRegistry.knownUncoveredSubjectRoots` -- siehe
// docs/architecture/dsgvo.adoc.
//
// **Welle V1.4.13 (USt-Voranmeldung, Nachweishilfe)** fuegt `posting.vat_rate`/`posting.vat_amount`
// und die Entity `vat_compliance_acknowledgment` hinzu. Vollstaendiges fachliches Modell, siehe
// docs/architecture/vat-return.adoc:
// - **Brutto bleibt brutto**: `posting.amount` ist und bleibt der Rechnungsbetrag INKLUSIVE USt --
//   diese Welle aendert diese Semantik NICHT (die Balance-Pruefung/jeder bestehende Bericht rechnet
//   weiterhin mit Bruttobetraegen). `vat_amount` ist ein zusaetzlich abgespaltener USt-ANTEIL des
//   ohnehin schon gebuchten Bruttobetrags, keine zweite, separate Buchung.
// - **Rundung, EINE Richtung**: `net = ROUND_HALF_UP(gross / (1 + p/100), 2)`, `vat = gross - net`
//   -- siehe `network.lapis.cloud.server.rpc.VatCalculator` KDoc. So gilt `net + vat == gross`
//   IMMER, per Konstruktion.
// - **Fuenf VatRate-Literale**: UNCLASSIFIED (nie klassifiziert -- NICHT "0 %"), NOT_SUBJECT (nicht
//   steuerbar, z. B. ideeller Bereich/Vermoegensverwaltung), ZERO (steuerbar, 0 %), REDUCED (7 %),
//   STANDARD (19 %). UNCLASSIFIED vs. NOT_SUBJECT ist bewusst zweigeteilt: eine echte UStVA fuehrt
//   "nicht klassifiziert" (Datenqualitaetsluecke) und "nicht steuerbar" (Rechtsaussage) in
//   verschiedenen Zeilen.
// - **Snapshot, nicht live abgeleitet**: `vat_amount` wird beim Posten (bzw. beim DRAFT->POSTED-
//   Uebergang erneut) aus `amount`/`vat_rate` berechnet und dann EINGEFROREN -- ein Bericht liest
//   immer den gespeicherten Wert, leitet ihn nie neu ab (dieselbe Doktrin wie
//   `journal_entry.donor_category`).
// - **Bewusst KEINE USt-Splitbuchung**: es entsteht keine automatische Netto-Erloes-/USt-
//   Verbindlichkeits-Buchung. Die Vier-Sphaeren-Ergebnisrechnung (FourSphereIncomeStatementDto)
//   zeigt Einnahmen deshalb weiterhin BRUTTO inklusive USt und widerspricht der USt-Vorschau
//   zwangslaeufig in der Zahlenhoehe -- beide Berichte sind fuer sich richtig, sie beantworten
//   verschiedene Fragen. Siehe docs/architecture/vat-return.adoc "Known contradiction".
// - **Keine (Sphaere x VatRate)-Plausibilisierung**: jede der 20 Kombinationen ist serverseitig
//   zulaessig (`VatRateSphereIndependenceTest`) -- die 7-%-Zweckbetrieb-Berechtigung haengt am
//   Wettbewerbsvorbehalt (§12 Abs.2 Nr.8a UStG), einer Ermessensfrage, die diese Software nicht
//   entscheidet.
// - `vat_compliance_acknowledgment` ist der exakte strukturelle Spiegel von
//   `dunning_compliance_acknowledgment` (34-dunning.kuml.kts) -- siehe der Entity-Kommentar dort
//   fuer die volle append-only-Begruendung.
//
// **Welle V1.9.289 (Rechenschaftsbericht R4a)** (V144__partg_report_r4.sql) adds `journal_entry.regional_chapter_id`: the reporting chapter of
// a booking, NULL = federal level. Set ONLY when the entry is inserted, never changed afterwards (a posted entry is immutable and no RPC
// updates it). No backfill: every pre-existing entry stays federal. Real FK -> regional_chapter, no cascade. A chapter treasurer (a plain
// member with a grant, see 58-regional-chapter.kuml.kts) may only book into and read the entries of the chapters granted.
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "Accounting") {
    applyProfile(ermMappingProfile)

    // Foundation-owned stub — id-only, mirrors the cross-domain-stub pattern established by every
    // prior domain's own Member stub. Only exists here so UmlToErmTransformer can resolve
    // journal_entry.created_by's FK target within this single-file evaluation.
    val member = classOf(name = "Member") {
        stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // Foundation-owned stub (V1.9.289, R4a) -- id-only, so UmlToErmTransformer can resolve journal_entry.regional_chapter_id.
    val regionalChapter = classOf(name = "RegionalChapter") {
        stereotype("Entity") { "tableName" to "regional_chapter"; "kotlinObjectName" to "RegionalChapterTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    // Normal-balance semantic (ASSET/EXPENSE = debit-normal; LIABILITY/EQUITY/INCOME =
    // credit-normal) -- drives GeneralLedgerCalculator's running-balance sign and, in a later
    // wave (V0.3.2), the P&L-vs-balance-sheet split.
    val ledgerAccountType = enumOf(name = "LedgerAccountType") {
        literal(name = "ASSET")
        literal(name = "LIABILITY")
        literal(name = "EQUITY")
        literal(name = "INCOME")
        literal(name = "EXPENSE")
    }

    // Soll/Haben.
    val postingSide = enumOf(name = "PostingSide") {
        literal(name = "DEBIT")
        literal(name = "CREDIT")
    }

    // Extend with e.g. REVERSED in a later Storno wave -- additive, cheap (see file header
    // "Explicit non-goals").
    val journalEntryStatus = enumOf(name = "JournalEntryStatus") {
        literal(name = "DRAFT")
        literal(name = "POSTED")
    }

    // The four strictly-separated Gemeinnützigkeit spheres (§§ 51-68 AO), assigned per posting
    // (DATEV KOST1 cost center 1/2/3/4) -- see the file header and the dedicated comment ahead of
    // `posting` below for the full placement/NOT-NULL rationale. Literal order is load-bearing:
    // AccountingSchemaDriftTest asserts ErmDataType.Enum.values in exactly this order, matching
    // network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere. Deliberately no fifth
    // "Sammelposten"/unassigned literal -- see comment ahead of `posting` classOf.
    val gemeinnuetzigkeitSphere = enumOf(name = "GemeinnuetzigkeitSphere") {
        literal(name = "IDEELLER_BEREICH") // DATEV KOST1 = 1
        literal(name = "VERMOEGENSVERWALTUNG") // KOST1 = 2
        literal(name = "ZWECKBETRIEB") // KOST1 = 3
        literal(name = "WIRTSCHAFTLICHER_GESCHAEFTSBETRIEB") // KOST1 = 4
    }

    // §62 AO reserve categories (V0.3.4), settable per EQUITY ledger_account -- see the dedicated
    // comment ahead of `ledgerAccount.reserveType` below for the placement/nullability rationale.
    // Literal order is load-bearing: AccountingSchemaDriftTest asserts ErmDataType.Enum.values in
    // exactly this order, matching network.lapis.cloud.shared.domain.ReserveType. §62 Abs.1 Nr.4
    // (Ruecklage zum Erwerb von Gesellschaftsrechten) is deliberately not offered -- out of scope,
    // rare for a Verein/Partei. Subsection citations here are a modelling aid, not a legal opinion
    // -- verify against the current AO before relying on them.
    val reserveType = enumOf(name = "ReserveType") {
        literal(name = "PROJEKTRUECKLAGE") // §62 Abs.1 Nr.1 -- zweckgebundene/Projekt-/Zweckerhaltungsruecklage
        literal(name = "FREIE_RUECKLAGE") // §62 Abs.1 Nr.3 -- percentage-capped general reserve
        literal(name = "WIEDERBESCHAFFUNGSRUECKLAGE") // §62 Abs.1 Nr.2 -- replacement reserve
        literal(name = "BETRIEBSMITTELRUECKLAGE") // §62 Abs.1 Nr.1 sub-case -- operating-funds reserve
    }

    // V0.3.6 Kostenstellen-/Projektbuchhaltung: an open-ended, user-created cost center/project
    // classification (DATEV KOST2 sense) -- unlike GemeinnuetzigkeitSphere/ReserveType (fixed
    // enums), a treasurer creates a new CostCenter per project/campaign/event as needed, so this is
    // a real persisted entity with its own id/lifecycle (create/deactivate/list -- exactly
    // LedgerAccount's own CRUD shape), not an enum literal. See the file header for the full
    // placement/optionality rationale.
    // §25 PartG donor classification (V0.5.1), a treasurer explicitly assigns per donation -- no
    // automatic inference of a donor's legal category from any other data (see file header). Used
    // on BOTH `external_donor.donor_category` (the donor's own intrinsic classification, NOT NULL)
    // and `journal_entry.donor_category` (a nullable SNAPSHOT of the effective category at post
    // time -- see file header). Literal order is load-bearing: AccountingSchemaDriftTest asserts
    // ErmDataType.Enum.values in exactly this order, matching
    // network.lapis.cloud.shared.domain.DonorCategory. The four structural literals
    // PUBLIC_LAW_CORPORATION/OVER_25_PERCENT_STATE_OWNED_COMPANY/
    // OTHER_PARTY_OR_PARLIAMENTARY_GROUP_ENTITY/PROFESSIONAL_OR_TRADE_ASSOCIATION are always
    // PROHIBITED by category alone (amount-independent) in
    // network.lapis.cloud.server.rpc.PartyDonationComplianceCalculator -- see that object's KDoc
    // for the full verdict logic and the "verify against current §25/25a/25c/25d PartG + a lawyer"
    // disclaimer that applies to every category-to-Absatz mapping below.
    val donorCategory = enumOf(name = "DonorCategory") {
        literal(name = "GERMAN_NATURAL_PERSON")
        literal(name = "EU_NATURAL_PERSON")
        literal(name = "NON_EU_FOREIGN_NATURAL_PERSON")
        literal(name = "GERMAN_COMPANY_OR_ORGANIZATION")
        literal(name = "PUBLIC_LAW_CORPORATION")
        literal(name = "OVER_25_PERCENT_STATE_OWNED_COMPANY")
        literal(name = "OTHER_PARTY_OR_PARLIAMENTARY_GROUP_ENTITY")
        literal(name = "PROFESSIONAL_OR_TRADE_ASSOCIATION")
        literal(name = "ANONYMOUS")
    }

    // Welle V1.4.13 "USt-Voranmeldung (Nachweishilfe)". Fuenf Literale, NOT NULL, kein Default-
    // Fallback in der Domaene selbst. UNCLASSIFIED ist NICHT "0 %", sondern "nie gefragt" -- jede
    // Bestandsbuchung tragt dieses Literal (V31__vat.sql DEFAULT) und wird im UStVA-Bericht separat
    // GEZAEHLT statt stillschweigend als nicht steuerbar mitsummiert. NOT_SUBJECT (nicht steuerbar,
    // ausserhalb der Umsatzsteuer: ideeller Bereich/Vermoegensverwaltung) und ZERO (steuerbar, 0 %)
    // sind bewusst zwei Literale: sie landen in einer echten UStVA in verschiedenen Zeilen.
    // Literalreihenfolge load-bearing (Schema-Drift-Test). Kein sqlType-Override -- der Generator
    // auto-sized VARCHAR(12) auf 'UNCLASSIFIED'; ein Override wuerde das ueberstimmen und den
    // Enum-Fallback-Pfad fuer die CHECK-Constraint unterdruecken (siehe posting.sphere-Kommentar).
    val vatRate = enumOf(name = "VatRate") {
        literal(name = "UNCLASSIFIED")
        literal(name = "NOT_SUBJECT")
        literal(name = "ZERO")
        literal(name = "REDUCED")
        literal(name = "STANDARD")
    }

    // V0.5.1 §25 PartG donor identity for a NON-member donor -- see file header for why a free-text
    // name alone could not reliably identify "the same donor" across bookings for the per-donor-
    // per-year aggregate thresholds. Deliberately useful to a plain Verein too (attributing a
    // non-member donation for a §10b EStG receipt) -- unlike the compliance CHECK itself, this
    // entity is NOT gated on organization_settings.is_political_party. Lifecycle is
    // create/deactivate/list/get only (deactivate never delete), mirroring `CostCenter` exactly, so
    // historical postings referencing a donor are never invalidated. Deliberately NO unique index
    // on `display_name` -- two real donors may share a name; identity is the id.
    val externalDonor = classOf(name = "ExternalDonor") {
        stereotype("Entity") { "tableName" to "external_donor"; "kotlinObjectName" to "ExternalDonorTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "displayName", type = "String") {
            stereotype("Column") { "columnName" to "display_name"; "sqlType" to "VARCHAR(300)" }
        }
        // NOT NULL -- the donor's own intrinsic classification, picked once at creation. See
        // `donorCategory` enum comment above.
        attribute(name = "donorCategory", type = donorCategory) {
            stereotype("Column") {
                "columnName" to "donor_category"
                "enumType" to "network.lapis.cloud.shared.domain.DonorCategory"
            }
        }
        attribute(name = "street", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "street"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "postalCode", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "postal_code"; "sqlType" to "VARCHAR(20)" }
        }
        attribute(name = "city", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "city"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "country", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "country"; "sqlType" to "VARCHAR(100)" }
        }
        // Deactivate instead of delete -- same "never remove a referenced entity" rule as
        // ledger_account.active/cost_center.active.
        attribute(name = "active", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "active" }
        }
    }

    val costCenter = classOf(name = "CostCenter") {
        stereotype("Entity") { "tableName" to "cost_center"; "kotlinObjectName" to "CostCenterTable" }
        stereotype("Index") {
            "columns" to listOf("code")
            "unique" to true
            "name" to "uq_cost_center_code"
        }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // Open-ended, user-created business key (V0.3.6, Kostenstellen/DATEV KOST2 sense) -- unlike
        // GemeinnuetzigkeitSphere/ReserveType (fixed enums), a treasurer creates a new CostCenter per
        // project/campaign/event as needed (e.g. "SOMMERFEST-2027"). Free text, UNIQUE.
        attribute(name = "code", type = "String") {
            stereotype("Column") { "columnName" to "code"; "sqlType" to "VARCHAR(50)" }
        }
        attribute(name = "name", type = "String") {
            stereotype("Column") { "columnName" to "name"; "sqlType" to "VARCHAR(200)" }
        }
        attribute(name = "description", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(1000)" }
        }
        // Deactivate instead of delete -- same "never remove a referenced entity" rule as
        // ledger_account.active.
        attribute(name = "active", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "active" }
        }
    }

    val ledgerAccount = classOf(name = "LedgerAccount") {
        stereotype("Entity") { "tableName" to "ledger_account"; "kotlinObjectName" to "LedgerAccountTable" }
        stereotype("Index") {
            "columns" to listOf("account_number")
            "unique" to true
            "name" to "uq_ledger_account_number"
        }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // SKR42 account number, e.g. "18000" (Bank). String, not Int -- some SKR42 accounts carry
        // leading zeros that are semantically significant (Kontenklasse is the leading digit),
        // e.g. "06500".
        attribute(name = "accountNumber", type = "String") {
            stereotype("Column") { "columnName" to "account_number"; "sqlType" to "VARCHAR(10)" }
        }
        attribute(name = "name", type = "String") {
            stereotype("Column") { "columnName" to "name"; "sqlType" to "VARCHAR(200)" }
        }
        // SKR42 Kontenklasse, 0-9 -- reference/reporting field only. See file header: unlike
        // SKR49, the Gemeinnützigkeit sphere is NOT derivable from this class under SKR42 -- it is
        // assigned per posting via a cost center (KOST1) -- see `posting.sphere` below (V0.3.3).
        attribute(name = "accountClass", type = "Int") {
            stereotype("Column") { "columnName" to "account_class" }
        }
        attribute(name = "type", type = ledgerAccountType) {
            stereotype("Column") { "columnName" to "type"; "enumType" to "network.lapis.cloud.shared.domain.LedgerAccountType" }
        }
        // Deactivate instead of delete -- an account with existing postings must never be removed.
        attribute(name = "active", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "active" }
        }
        // §62 AO reserve category (V0.3.4). NULLABLE -- most ledger_account rows are ordinary
        // Bestands-/Erfolgskonten, not reserves; only a treasurer-designated EQUITY reserve account
        // carries one. Placement is per-LedgerAccount (not per-Posting, unlike `sphere` above)
        // because reserves are modelled as ordinary EQUITY accounts (see file header) -- the
        // *account itself* is the reserve, so its §62 category is a property of the account, not of
        // any individual booking line into it. Cross-column rule "reserveType only on an EQUITY
        // account" is enforced at the service layer (AccountingService), not here -- same class of
        // constraint as the balance invariant, not expressible as a single-row CHECK. Deliberately
        // NO `sqlType` override -- see the proven nullable-enum path this follows (election
        // .targetRole/CommitteeRole, dsgvo_audit_log.actorRole/AccountRole): omitting `sqlType` lets
        // the generator auto-size VARCHAR to the longest literal ("WIEDERBESCHAFFUNGSRUECKLAGE" = 27
        // chars) and keeps the enum-fallback CHECK constraint.
        attribute(name = "reserveType", type = reserveType) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "reserve_type"; "enumType" to "network.lapis.cloud.shared.domain.ReserveType" }
        }
        // V0.3.5 Kassenbuch: identifies this LedgerAccount as a physical cash register (Kasse), as
        // opposed to a bank account or receivable that happens to share the same SKR42 Kontenklasse 1
        // ("liquide Mittel") -- see file header for why accountClass alone cannot distinguish Kasse
        // (16000) from Bank (18000)/Forderungen (12000) within class 1 (confirmed by DevSeedData.kt).
        // Only ever true when `type` is ASSET, enforced at the service layer
        // (AccountingService.requireCashRegisterOnlyOnAsset) -- same class of cross-column constraint
        // as `reserveType` only-on-EQUITY above, not expressible as a single-row CHECK.
        attribute(name = "isCashRegister", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "is_cash_register" }
        }
    }

    val journalEntry = classOf(name = "JournalEntry") {
        stereotype("Entity") { "tableName" to "journal_entry"; "kotlinObjectName" to "JournalEntryTable" }
        stereotype("Index") { "columns" to listOf("entry_date"); "name" to "idx_journal_entry_date" }
        stereotype("Index") { "columns" to listOf("status"); "name" to "idx_journal_entry_status" }
        stereotype("Index") { "columns" to listOf("regional_chapter_id", "entry_date"); "name" to "ix_journal_entry_chapter_date" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // NOT "date" -- reserved SQL keyword, see file header.
        attribute(name = "entryDate", type = "LocalDate") {
            stereotype("Column") { "columnName" to "entry_date" }
        }
        attribute(name = "description", type = "String") {
            stereotype("Column") { "columnName" to "description"; "sqlType" to "VARCHAR(500)" }
        }
        // Belegnummer. NOT "reference" -- reserved SQL keyword, see file header.
        attribute(name = "voucherReference", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "voucher_reference"; "sqlType" to "VARCHAR(100)" }
        }
        // Real FK -> member (id), NOT NULL. Plain «Column» UUID attribute — association-to-FK
        // naming would derive "member_id", not the real schema's "created_by".
        attribute(name = "createdBy", type = "UUID") {
            stereotype("Column") { "columnName" to "created_by"; "fkEntity" to "Member" }
        }
        attribute(name = "status", type = journalEntryStatus) {
            stereotype("Column") { "columnName" to "status"; "enumType" to "network.lapis.cloud.shared.domain.JournalEntryStatus" }
        }
        // Set on DRAFT -> POSTED.
        attribute(name = "postedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "posted_at" }
        }
        attribute(name = "createdAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "created_at" }
        }
        // V0.4.1 Spendenbescheinigung: nullable donor attribution. Only meaningful when this
        // entry contains at least one posting against an INCOME ledger account -- enforced at
        // the service layer (AccountingService), not a CHECK constraint, same class of
        // cross-row invariant as the balance check. Plain «Column» UUID attribute, not a UML
        // association -- association-derived FK naming would yield "member_id", not the real
        // "donor_member_id" column (same naming-gap class as `createdBy` above).
        attribute(name = "donorMemberId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "donor_member_id"; "fkEntity" to "Member" }
        }
        // V0.5.1 §25 PartG: nullable SNAPSHOT of the effective DonorCategory at post time -- see
        // file header for why this is a snapshot (POSTED immutability) rather than a live read of
        // external_donor.donor_category. Non-null iff this entry is "a donation subject to the §25
        // PartG check" (member donation, external donation, or explicit ANONYMOUS) -- enforced at
        // the service layer (AccountingService.requireDonorMutualExclusionAndCategory), not a CHECK
        // constraint (cross-column rule spanning donor_member_id/external_donor_id/donor_category,
        // same class as the balance invariant). Deliberately no `sqlType` override -- same proven
        // nullable-enum auto-sizing path as `reserveType` above (longest literal
        // "OTHER_PARTY_OR_PARLIAMENTARY_GROUP_ENTITY" = 41 chars).
        attribute(name = "donorCategory", type = donorCategory) {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") {
                "columnName" to "donor_category"
                "enumType" to "network.lapis.cloud.shared.domain.DonorCategory"
            }
        }
        // V1.9.289 (R4a): reporting chapter, NULL = federal. See the file header addendum.
        attribute(name = "regionalChapterId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "regional_chapter_id"; "fkEntity" to "RegionalChapter" }
        }
        // V1.9.399 (V202, hand-edited table): request id of an idempotent manual posting, its content fingerprint, and the origin of the
        // entry (NULL = booked before V1.9.399). The reversal link (journal_entry_reversal, V203) and the fiscal-year close tables (V204)
        // are hand-written Exposed tables outside db/generated.
        attribute(name = "clientRequestId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "client_request_id" }
        }
        attribute(name = "clientRequestFingerprint", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "client_request_fingerprint"; "sqlType" to "VARCHAR(64)" }
        }
        attribute(name = "origin", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "origin"; "sqlType" to "VARCHAR(24)" }
        }
    }

    val posting = classOf(name = "Posting") {
        stereotype("Entity") { "tableName" to "posting"; "kotlinObjectName" to "PostingTable" }
        stereotype("Index") { "columns" to listOf("journal_entry_id"); "name" to "idx_posting_journal_entry" }
        stereotype("Index") { "columns" to listOf("ledger_account_id"); "name" to "idx_posting_ledger_account" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "side", type = postingSide) {
            stereotype("Column") { "columnName" to "side"; "enumType" to "network.lapis.cloud.shared.domain.PostingSide" }
        }
        // Explicit sqlType override -- kUML's bare BigDecimal default is DECIMAL(19,2); pinned to
        // DECIMAL(15,2) here (same mechanism as contribution.amountDue -> DECIMAL(12,2),
        // ltr_balance.balance_ltr -> DECIMAL(18,2)). Always > 0 -- enforced at the service layer
        // (JournalEntryBalance), not via CHECK (Exposed emits no CHECK constraints for generated
        // Table objects in this wave, see every prior domain's own "Note: N check constraint(s)
        // ... not emitted" comment).
        attribute(name = "amount", type = "BigDecimal") {
            stereotype("Column") { "columnName" to "amount"; "sqlType" to "DECIMAL(15,2)" }
        }
        // V0.3.3: mandatory (NOT NULL) Gemeinnützigkeit sphere -- see the dedicated file-header
        // comment above for the full per-posting-placement / no-default rationale. Deliberately NOT
        // `multiplicity = Multiplicity(0, 1)` (the nullable idiom used e.g. by
        // journal_entry.voucherReference/postedAt) -- omitting multiplicity yields a NOT NULL
        // column, matching `side`/`amount` above. Deliberately no `sqlType` override either -- the
        // generator auto-sizes the VARCHAR to the longest literal
        // ("WIRTSCHAFTLICHER_GESCHAEFTSBETRIEB" = 34 chars), exactly as `side` -> VARCHAR(6) and
        // `type`/`status` above do; an explicit sqlType would fight that auto-sizing and can
        // suppress the enum-fallback path that emits the CHECK constraint.
        attribute(name = "sphere", type = gemeinnuetzigkeitSphere) {
            stereotype("Column") { "columnName" to "sphere"; "enumType" to "network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere" }
        }
        // Welle V1.4.13. NOT NULL, kein multiplicity(0,1) -- "keine USt-Einordnung" ist ein Literal
        // (UNCLASSIFIED), nicht NULL: EIN Ort der Wahrheit, kein Report-/Mapper-/Testpfad muss je
        // `null` UND ein Enum-Literal behandeln (Tesler-Entscheidung).
        attribute(name = "vatRate", type = vatRate) {
            stereotype("Column") { "columnName" to "vat_rate"; "enumType" to "network.lapis.cloud.shared.domain.VatRate" }
        }
        // Welle V1.4.13. SNAPSHOT, beim Posten eingefroren -- dieselbe Doktrin wie
        // journal_entry.donor_category (siehe dessen Kommentar): ein POSTED-Eintrag ist unveraenderlich,
        // also darf eine spaetere Aenderung der Rundungsregel oder eines Steuersatzes keinen bereits
        // eingereichten Berichtszeitraum rueckwirkend umschreiben. DECIMAL(15,2) wie amount.
        attribute(name = "vatAmount", type = "BigDecimal") {
            stereotype("Column") { "columnName" to "vat_amount"; "sqlType" to "DECIMAL(15,2)" }
        }
    }

    // Welle V1.4.13 "USt-Voranmeldung (Nachweishilfe)". Exakter struktureller Spiegel von
    // dunning_compliance_acknowledgment (34-dunning.kuml.kts) / sepa_compliance_acknowledgment
    // (33-payments.kuml.kts) -- append-only Nachweis, WER WELCHE VatComplianceDisclaimer-Version
    // quittiert hat, niemals ein blosses Boolean-Umschalten. Platziert HIER (nicht in einer eigenen
    // 47-vat.kuml.kts) weil dieses File den Member-Stub schon hat und AccountingSchemaDriftTest nur
    // um eine Entity erweitert werden muss -- die zwei tragenden Spalten (vat_rate/vat_amount) liegen
    // ohnehin auf `posting` in diesem File.
    val vatComplianceAcknowledgment = classOf(name = "VatComplianceAcknowledgment") {
        stereotype("Entity") {
            "tableName" to "vat_compliance_acknowledgment"
            "kotlinObjectName" to "VatComplianceAcknowledgmentTable"
        }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        attribute(name = "acknowledgedByMemberId", type = "UUID") {
            stereotype("Column") { "columnName" to "acknowledged_by_member_id"; "fkEntity" to "Member" }
        }
        attribute(name = "acknowledgedAt", type = "LocalDateTime") {
            stereotype("Column") { "columnName" to "acknowledged_at" }
        }
        attribute(name = "disclaimerVersion", type = "String") {
            stereotype("Column") { "columnName" to "disclaimer_version"; "sqlType" to "VARCHAR(20)" }
        }
        attribute(name = "disclaimerSha256", type = "String") {
            stereotype("Column") { "columnName" to "disclaimer_sha256"; "sqlType" to "VARCHAR(64)" }
        }
    }

    // posting.journal_entry_id -> journal_entry (id): association-derived default matches.
    association(source = journalEntry, target = posting, id = "assoc-journal-entry-posting") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "journalEntryId" }
    }

    // posting.ledger_account_id -> ledger_account (id): association-derived default matches.
    association(source = ledgerAccount, target = posting, id = "assoc-ledger-account-posting") {
        source { multiplicity("1") }
        target { multiplicity("0..*"); role = "ledgerAccountId" }
    }

    // posting.cost_center_id -> cost_center (id): association-derived default matches. Nullable --
    // V0.3.6: most postings (membership dues, routine bills) have no project/campaign association;
    // only a booking tied to a specific cost center gets one. See file header for the full
    // open-ended-entity rationale (unlike sphere, which is a mandatory fixed-enum classification).
    association(source = costCenter, target = posting, id = "assoc-cost-center-posting") {
        source { multiplicity("0..1") }
        target { multiplicity("0..*"); role = "costCenterId" }
    }

    // journal_entry.external_donor_id -> external_donor (id): association-derived default matches
    // (unlike donor_member_id, whose derived default "member_id" would be wrong -- that one stays
    // a plain «Column» fkEntity, see the journal_entry.donorMemberId comment above). V0.5.1 §25
    // PartG: nullable -- most journal entries are not a donation at all, and even a donation may be
    // attributed to a member instead (mutually exclusive, enforced at the service layer).
    association(source = externalDonor, target = journalEntry, id = "assoc-external-donor-journal-entry") {
        source { multiplicity("0..1") }
        target { multiplicity("0..*"); role = "externalDonorId" }
    }
}
