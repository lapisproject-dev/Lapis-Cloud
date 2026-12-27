// OrganizationSettings domain (V0.4.1, Serienbrief/PDF engine) -- the issuing association's own
// letterhead (name/address), bank details (for a Beitragsrechnung's payment instructions) and
// Gemeinnuetzigkeit tax-exemption reference (Freistellungsbescheid: issuing Finanzamt + date, for
// a Spendenbescheinigung) needed to mail-merge the three V0.4.1 letter templates. None of this
// data existed anywhere in the domain before this wave.
//
// Deliberately a genuinely new, independent, single-row entity -- NOT a general-purpose CMS/
// settings system. "Exactly one row" is enforced by convention only (same limitation as every
// other cross-row invariant in this codebase, e.g. the accounting balance check), not a DB
// constraint: the row is seeded once, unconditionally, directly in V1__baseline.sql with a fixed
// sentinel id (00000000-0000-0000-0000-0000000000f2) -- NOT via DevSeedData, which is opt-in/
// demo-gated (LAPIS_SEED_DEMO_DATA=true) and must never gate a real capability like letterhead
// data existing at all. `name` is the only NOT NULL field besides `id`, seeded with a placeholder
// so a fresh deployment never renders a blank letterhead; every other field is nullable until an
// ADMIN configures it via updateOrganizationSettings.
//
// No associations at all -- this entity has no FK to member or to any other table, so it needs
// neither a cross-domain Member stub nor a PersonalDataRegistry.noPersonalDataAllowlist entry
// (PersonalDataCoverageTest's information_schema walk only inspects FKs that reference
// member(id); this table has none).
//
// V0.4.2 (Letterxpress postal-mail dispatch) adds one more field: `postalMailEnabled` -- an
// explicit opt-in gate for the new postal-dispatch path, NOT NULL, defaults to FALSE. See that
// attribute's own comment below and `network.lapis.cloud.server.rpc.PostalMailService` KDoc for
// the runtime gate it backs.
//
// V0.6.4 (Politiker-Profile und Politiker-Ranking) adds one more field: `politicianRankingEnabled`
// -- an explicit opt-in gate for the whole feature, NOT NULL, defaults to FALSE. Same "independent
// flag, not folded into isPoliticalParty" reasoning `postalMailEnabled` already established --
// see that attribute's own comment below and `20-politician.kuml.kts`'s own file header addendum.
//
// V0.6.2 (LTR-Auktion) adds two more fields: `auctionEnabled` (opt-in gate, NOT NULL, defaults to
// FALSE) and `auctionMaxValueLtr` (nullable ADMIN-configurable per-auction value cap, no default =
// no cap). UNLIKE `postalMailEnabled`/`politicianRankingEnabled` above, `auctionEnabled` is
// deliberately NOT part of `OrganizationSettingsService.updateOrganizationSettings`'s writable
// column set -- it can only be flipped on via the auditable disclaimer-acknowledgment RPC
// `AuctionService.enableAuction` (see `21-auction.kuml.kts`'s own file header and
// `network.lapis.cloud.server.rpc.AuctionComplianceDisclaimer` KDoc) or off via
// `AuctionService.disableAuction`. `auctionMaxValueLtr` is set via
// `AuctionService.setAuctionMaxValueLtr`, also bypassing the generic update path -- both fields
// are therefore modelled here (this is still the single row that owns them) but read-only from
// `OrganizationSettingsService`'s own perspective; see that class's KDoc.
//
// **Welle V1.2.1 "Zahlungs-Fundament"** (vault "Lapis Cloud V1.2 -- Zahlungsverkehr" plan §§
// 2.4/3.5/6.1) adds two independent groups of fields:
//  - **Compliance-Gates** `sepaDebitEnabled`/`paymentGatewayEnabled` (+ `paymentGatewayProvider`,
//    which provider an enabled gateway gate names) -- SAME "opt-in gate, NOT part of the generic
//    `updateOrganizationSettings` write-set" treatment `auctionEnabled` already established above.
//    Settable ONLY via the new `ISepaService.enableSepaDebit`/`disableSepaDebit` and
//    `IPaymentGatewayService.enablePaymentGateway`/`disablePaymentGateway`
//    (V1.9.206: `enablePaymentGateway` additionally requires a COMPLETE account mapping -- bank, contribution,
//    donation and event income account, see `network.lapis.cloud.shared.domain.financeSetupStatusOf`; the
//    fee account stays optional)
//    (`network.lapis.cloud.server.rpc.SepaComplianceDisclaimer`/`PaymentGatewayComplianceDisclaimer`
//    disclaimer-acknowledgment flow, mirroring `AuctionComplianceDisclaimer` exactly). Neither gate
//    has any real functionality behind it yet in V1.2.1 (SEPA mandates/PSP webhooks are V1.2.2/
//    V1.2.4) -- the gate exists now so those later sub-waves find it already built and reviewed.
//    `sepaCreditorId`/`sepaCreditorName`/`sepaPrenotificationDays` (plan § 2.4) were DELIBERATELY
//    NOT added in V1.2.1 -- they configure SEPA batch/pre-notification behaviour that did not exist
//    yet. Same reasoning for `dunningEnabled` (V1.2.3, still not added).
//  - **Welle V1.2.2 "SEPA-Lastschriftmandate"** (vault "sepa_v1.2.2_plan.md" Teil 1.2 D-4) adds
//    exactly those three fields now, alongside `sepa_mandate`/`sepa_debit_batch`/`sepa_debit_item`/
//    `sepa_return` in `33-payments.kuml.kts`. `sepaCreditorId` is nullable -- the Gläubiger-
//    Identifikationsnummer must be applied for at the Deutsche Bundesbank first (E-11); until it is
//    set, `ISepaService.generateBatchFile` refuses with an actionable message, everything else
//    (mandates, batch creation/notification) works. `sepaPrenotificationDays` is NOT NULL, default
//    14 (`SepaPrenotificationCalculator.FULL_NOTICE_DAYS`). All three are settable ONLY via
//    `ISepaService.updateSepaCreditorSettings`, never via the generic `updateOrganizationSettings`
//    -- same read-only-from-OrganizationSettingsService treatment as `sepaDebitEnabled` above.
//  - **Kontenzuordnung Zahlungsverkehr** `paymentBankAccountId`/`paymentFeeAccountId`/
//    `contributionIncomeAccountId` (plan § 3.5's "Konten-Zuordnung ist konfigurierbar, nicht
//    hartkodiert") -- which SKR42 `LedgerAccount`s `ContributionPostingBridge` books a manually
//    marked-paid contribution into. All three nullable; while any is unset the bridge is a no-op
//    (degrades, does not throw) and `markContributionPaid` behaves exactly as before this wave --
//    see `ContributionPostingBridge` KDoc. UNLIKE the two gates above, these ARE part of the
//    generic `updateOrganizationSettings` write-set (plain configuration, not a liability-relevant
//    feature toggle) -- see `OrganizationSettingsService` KDoc.
//
// **Welle V1.2.8 "PSP-Checkout (Stripe)"** (GitHub Issue #6) adds the fourth ledger-account mapping
// this file's header previously deferred under the placeholder name "V1.2.4" (renumbered away
// before that work started -- every such reference in this repo has been corrected to V1.2.8):
// `donationIncomeAccountId`, where `DonationPostingBridge` books a gateway donation's brutto
// amount as income. Same nullable/degrades-to-no-op/generic-write-set treatment as the three
// existing V1.2.1 mapping columns above.
//
// **Welle V1.4.11 "Reisekostenabrechnung für Vorstand und Funktionsträger"** adds three fields:
//  - `travelExpenseAccountId` -- a sixth ledger-account mapping, same nullable/degrades-to-no-op/
//    generic-write-set treatment as `eventIncomeAccountId` above. Which SKR42 `LedgerAccount`
//    `network.lapis.cloud.server.rpc.TravelExpensePostingBridge` books an approved reimbursement's
//    debit side into (an EXPENSE account, not INCOME -- this is the first "Geld raus" mapping in
//    this file).
//  - `travelMileageRatePerKm`/`travelPerDiemRate` -- the two operator-configured reimbursement
//    rates. Deliberately NOT part of `OrganizationSettingsInput`/`OrganizationSettingsDto` --
//    unlike every ledger-account mapping above, their read path is `ITravelExpenseService
//    .getTravelExpenseRates()` (every authenticated member -- the self-service form needs them,
//    but `getOrganizationSettings()` is TREASURER/BOARD/ADMIN-gated) and their write path is
//    `ITravelExpenseService.updateTravelExpenseRates()` (ADMIN) -- the same "only ever
//    settable/readable through the owning service, invisible to the generic update path" tier
//    `auctionEnabled`/`sepaDebitEnabled` already establish above, for the opposite reason (a
//    narrower read gate, not a disclaimer-gated write). NO DEFAULT on either (Design-Team
//    ruling): a pre-filled 0.30 €/km would be a legal figure frozen into the codebase that nobody
//    would ever remember to update -- `NULL` means "not configured", and
//    `TravelExpenseService.addLine` refuses a line of the corresponding kind while its rate is
//    unset rather than silently booking a wrong amount.
//
// **Welle V1.4.13 "USt-Voranmeldung (Nachweishilfe)"** adds two fields:
//  - `vatEnabled` -- opt-in gate, NOT NULL, defaults to FALSE. Same READ-ONLY-here treatment as
//    `dunningEnabled` above -- absent from `OrganizationSettingsInput`, settable ONLY via
//    `IVatService.enableVat` (disclaimer-acknowledgment)/`disableVat`. See 10-accounting.kuml.kts
//    file header addendum and `network.lapis.cloud.server.rpc.VatService` KDoc.
//  - `isKleinunternehmer` -- an ORDINARY ADMIN-writable field (part of the generic
//    `updateOrganizationSettings` write-set, same tier as `isPoliticalParty`), NOT NULL, defaults
//    to FALSE. Only has an observable effect while `vatEnabled == true` -- see
//    `IAccountingService.getVatReturnPreview` KDoc. Deliberately NOT gated by a disclaimer of its
//    own: it is a factual §19 UStG status the organization already holds or does not, not a new
//    liability this platform introduces -- the risk-relevant act is `enableVat` itself.
//
// **Welle V1.9.10 "Mitgliederzahl-Sichtbarkeit"** adds one field: `showPublicMemberCount` -- an
// ORDINARY ADMIN-writable field (part of the generic `updateOrganizationSettings` write-set, same
// tier as `politicianRankingEnabled`), NOT NULL, defaults to TRUE. This is the only Boolean field
// in this file whose default is TRUE rather than FALSE -- every other opt-in gate above defaults
// to the more conservative "off" state, but this one is an opt-OUT: the pre-existing behaviour
// (member count always public) must not change for any existing organization when this column is
// introduced, so the safe default is "visible". Controls whether
// `network.lapis.cloud.server.PublicTransparencyReader.loadStats` includes the active member
// count at all -- when FALSE, the count is not even queried, not merely hidden in the renderer
// (see that class's KDoc for the "hiding must not happen only in the renderer" rationale).
// **Welle V1.9.38 "Einheitliche Zeitzonen"** adds one field: `timezone` -- the IANA zone id of the
// organization (NOT NULL, defaults to 'Europe/Berlin', so every existing instance keeps today's
// behaviour). It is the zone in which class-B wall-clock values (event times, poll deadlines) are
// typed in and in which class-A system timestamps (UTC) are displayed. Deliberately NOT part of the
// generic `updateOrganizationSettings` write-set (mass-assignment guard): settable ONLY through
// `IOrganizationTimeZoneService.updateOrganizationTimeZone` (ADMIN, validated against an allow-list,
// audited), because changing it re-interprets the real instant of every open class-B deadline.
// See docs/architecture/time-and-timezones.adoc.
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "OrganizationSettings") {
    applyProfile(ermMappingProfile)

    // Accounting-owned stub — id-only, mirrors the cross-domain-stub pattern every other domain's
    // own Member stub already establishes (e.g. 01-contribution.kuml.kts). Only exists here so
    // UmlToErmTransformer can resolve the three V1.2.1 payment-account-mapping attributes' FK
    // target within this single-file evaluation.
    val ledgerAccount = classOf(name = "LedgerAccount") {
        stereotype("Entity") { "tableName" to "ledger_account"; "kotlinObjectName" to "LedgerAccountTable" }
        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
    }

    val organizationSettings = classOf(name = "OrganizationSettings") {
        stereotype("Entity") { "tableName" to "organization_settings"; "kotlinObjectName" to "OrganizationSettingsTable" }

        attribute(name = "id", type = "UUID") {
            stereotype("Id")
            stereotype("Column") { "columnName" to "id" }
        }
        // NOT NULL -- see file header: seeded with a placeholder so a fresh deployment never
        // renders a blank letterhead.
        attribute(name = "name", type = "String") {
            stereotype("Column") { "columnName" to "name"; "sqlType" to "VARCHAR(300)" }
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
        // Used to render a Beitragsrechnung's payment instructions.
        attribute(name = "bankIban", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "bank_iban"; "sqlType" to "VARCHAR(34)" }
        }
        attribute(name = "bankBic", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "bank_bic"; "sqlType" to "VARCHAR(11)" }
        }
        // §5 Abs.1 Nr.9 KStG / Gemeinnuetzigkeit: the Freistellungsbescheid-issuing Finanzamt --
        // required (together with taxExemptionDate) for a legally complete Spendenbescheinigung.
        attribute(name = "taxExemptionAuthority", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "tax_exemption_authority"; "sqlType" to "VARCHAR(300)" }
        }
        attribute(name = "taxExemptionDate", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "tax_exemption_date" }
        }
        // V0.4.1 (fix wave): Spendenbescheinigung legal basis differs materially between a
        // gemeinnuetziger Verein (§ 10b EStG, tax DEDUCTION) and a political party (§ 34g EStG,
        // tax CREDIT/"Steuerermaessigung", different official BMF Muster wording, different caps)
        // -- see SpendenbescheinigungPdfGenerator KDoc. NOT NULL, defaults to FALSE (association)
        // since that is the more common/default case and the pre-existing baseline seed row must
        // not suddenly render as a party receipt.
        attribute(name = "isPoliticalParty", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "is_political_party" }
        }
        // V0.4.2 Letterxpress postal-mail dispatch: explicit opt-in gate, NOT NULL, defaults to
        // FALSE. Postal dispatch sends a member's postal address (PII) to a third-party data
        // processor (Letterxpress) -- enabling this in real operation requires the association/
        // party to have a Data Processing Agreement (Auftragsverarbeitungsvertrag/AVV) with
        // Letterxpress in place FIRST (organizational/legal precondition, not something code can
        // enforce). ADMIN-only to set, same tier as every other OrganizationSettings field (via
        // updateOrganizationSettings). See network.lapis.cloud.server.rpc.PostalMailService
        // KDoc for the runtime gate this backs.
        attribute(name = "postalMailEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "postal_mail_enabled" }
        }
        // V0.6.4 Politiker-Profile und Politiker-Ranking: explicit opt-in gate, NOT NULL, defaults
        // to FALSE. Independent of isPoliticalParty -- see file header addendum above and
        // 20-politician.kuml.kts's own file header for the rationale. ADMIN-only to set, same tier
        // as every other OrganizationSettings field (via updateOrganizationSettings).
        attribute(name = "politicianRankingEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "politician_ranking_enabled" }
        }
        // V0.6.2 LTR-Auktion: explicit opt-in gate, NOT NULL, defaults to FALSE. Read-only from
        // OrganizationSettingsService's own update path -- see file header addendum above and
        // 21-auction.kuml.kts's own file header for the full rationale. Settable ONLY via
        // AuctionService.enableAuction (requires the disclaimer-acknowledgment flow)/disableAuction.
        attribute(name = "auctionEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "auction_enabled" }
        }
        // V0.6.2 LTR-Auktion: nullable, no default = no cap. ADMIN-configurable value ceiling (in
        // LTR, never Oracle-derived) applied only to a NEW listing's startingBidLtr/buyNowPriceLtr
        // -- see 21-auction.kuml.kts file header. Settable ONLY via
        // AuctionService.setAuctionMaxValueLtr, bypassing the generic update path -- see file
        // header addendum above.
        attribute(name = "auctionMaxValueLtr", type = "BigDecimal") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "auction_max_value_ltr"; "sqlType" to "DECIMAL(18,2)" }
        }
        // V1.9.320 (V166) Auktionen in Euro mit Direktzahlung: instance switch, NOT NULL, defaults to FALSE. NOT part of the
        // updateOrganizationSettings write set (same treatment as auctionEnabled above) -- settable ONLY via
        // AuctionService.setAuctionFiatEnabled, which requires the OPERATOR disclaimer acknowledgment when switching ON. See
        // 21-auction.kuml.kts file header "Fiat path".
        attribute(name = "auctionFiatEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "auction_fiat_enabled" }
        }
        // V1.2.1 Zahlungs-Fundament: opt-in gate, NOT NULL, defaults to FALSE. Same read-only-from-
        // OrganizationSettingsService treatment as auctionEnabled above -- see file header addendum.
        // Settable ONLY via ISepaService.enableSepaDebit (disclaimer-acknowledgment)/disableSepaDebit.
        attribute(name = "sepaDebitEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "sepa_debit_enabled" }
        }
        // V1.2.1 Zahlungs-Fundament: opt-in gate, NOT NULL, defaults to FALSE. Same treatment as
        // sepaDebitEnabled above. Settable ONLY via IPaymentGatewayService.enablePaymentGateway
        // (disclaimer-acknowledgment)/disablePaymentGateway. V1.9.206: enabling is refused with a ConflictException
        // while the finance setup is incomplete (4 required account mappings); an already enabled gateway is never switched off by it.
        attribute(name = "paymentGatewayEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "payment_gateway_enabled" }
        }
        // V1.2.1 Zahlungs-Fundament: nullable, which provider an ENABLED gateway gate names
        // (PAYPAL/STRIPE -- network.lapis.cloud.shared.domain.PaymentProvider). Set together with
        // paymentGatewayEnabled by IPaymentGatewayService.enablePaymentGateway, same read-only
        // treatment.
        attribute(name = "paymentGatewayProvider", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "payment_gateway_provider"; "sqlType" to "VARCHAR(8)" }
        }
        // V1.2.1 Zahlungs-Fundament (plan § 3.5 "Konten-Zuordnung ist konfigurierbar"). Nullable FK
        // -> ledger_account. Part of the GENERIC updateOrganizationSettings write-set (plain
        // configuration, not a liability-relevant feature toggle) -- see file header addendum.
        attribute(name = "paymentBankAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "payment_bank_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // V1.2.1 Zahlungs-Fundament. Nullable FK -> ledger_account -- where a PSP fee (if the
        // provider reports one) is booked as expense. Unused until fee_amount can ever be non-null
        // (V1.2.4), but configured alongside the other two account-mapping fields from the start.
        attribute(name = "paymentFeeAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "payment_fee_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // V1.2.1 Zahlungs-Fundament. Nullable FK -> ledger_account -- where a contribution's
        // brutto amount is booked as income (e.g. "40000 Echte Mitgliedsbeiträge"). See
        // ContributionPostingBridge KDoc for the full booking shape.
        attribute(name = "contributionIncomeAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "contribution_income_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // V1.2.8 PSP-Checkout (Stripe). Nullable FK -> ledger_account -- where a gateway donation's
        // brutto amount is booked as income. See DonationPostingBridge KDoc for the full booking
        // shape.
        attribute(name = "donationIncomeAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "donation_income_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // V1.2.2 SEPA-Lastschriftmandate (plan D-4/E-11). Nullable -- unset until an ADMIN applies
        // for and enters the Bundesbank Gläubiger-Identifikationsnummer. Settable ONLY via
        // ISepaService.updateSepaCreditorSettings -- see file header addendum.
        attribute(name = "sepaCreditorId", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "sepa_creditor_id"; "sqlType" to "VARCHAR(35)" }
        }
        // V1.2.2 SEPA-Lastschriftmandate. Nullable, the creditor's own name as it appears in the
        // pain.008 file's GrpHdr/InitgPty and PmtInf/Cdtr elements.
        attribute(name = "sepaCreditorName", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "sepa_creditor_name"; "sqlType" to "VARCHAR(70)" }
        }
        // V1.2.2 SEPA-Lastschriftmandate. NOT NULL, defaults to
        // SepaPrenotificationCalculator.FULL_NOTICE_DAYS (14) -- see that object's own KDoc for the
        // legal-status disclosure this default rests on.
        attribute(name = "sepaPrenotificationDays", type = "Int") {
            defaultValue = "14"
            stereotype("Column") { "columnName" to "sepa_prenotification_days" }
        }
        // V1.2.7 Automatisiertes Mahnwesen. Opt-in gate, NOT NULL, defaults to FALSE. Same read-
        // only-from-OrganizationSettingsService treatment as sepaDebitEnabled/auctionEnabled above
        // -- see 34-dunning.kuml.kts file header. Settable ONLY via
        // IDunningService.enableDunning (disclaimer-acknowledgment)/disableDunning.
        attribute(name = "dunningEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "dunning_enabled" }
        }
        // Welle V1.4.3.1 "Veranstaltungen". Nullable FK -> ledger_account -- where a confirmed
        // participation-fee payment's brutto amount is booked as income (see
        // network.lapis.cloud.server.rpc.EventFeePostingBridge). Part of the GENERIC
        // updateOrganizationSettings write-set, same treatment as paymentBankAccountId above.
        attribute(name = "eventIncomeAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "event_income_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // Welle V1.4.3.1. NOT NULL, defaults to ZWECKBETRIEB (a satzungsgemaesse Bildungs-/
        // Informationsveranstaltung, §65 AO) -- the organization-wide Gemeinnuetzigkeit sphere every
        // confirmed event-fee payment is booked under. Deliberately a plain String column here (type
        // "String", not a locally re-declared enum) rather than a per-event field -- see
        // 39-events.kuml.kts file header "OF-1"; the actual VALUES reuse
        // network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere's four literals (10-accounting
        // .kuml.kts), hand-wired onto OrganizationSettingsTable.eventIncomeSphere as an
        // enumerationByName<GemeinnuetzigkeitSphere> column -- same "type=String in the model,
        // enum-typed in the hand-edited generated Table" pattern this file's own paymentGatewayProvider
        // attribute already establishes.
        attribute(name = "eventIncomeSphere", type = "String") {
            defaultValue = "ZWECKBETRIEB"
            stereotype("Column") { "columnName" to "event_income_sphere"; "sqlType" to "VARCHAR(34)" }
        }
        // Welle V1.4.5.2 "DATEV-Format-Export". Die zwei Kopfzeilen-Pflichtangaben des DATEV-EXTF-
        // Buchungsstapels (Felder 11/12), die der Steuerberater vergibt -- nicht der Verein. Beide
        // nullable: solange sie unkonfiguriert sind, verweigert der Export mit einem benannten
        // Blocker (kein stiller Teilexport). Teil des GENERISCHEN updateOrganizationSettings-
        // Write-Sets, gleiche Stufe wie paymentBankAccountId -- kein Disclaimer-Gate, kein
        // Haftungs-Toggle. Die Sachkontenlaenge (Kopfzeilenfeld 14) ist BEWUSST kein Attribut hier
        // -- sie wird aus ledger_account.account_number abgeleitet, siehe
        // DatevBuchungsstapelWriter KDoc.
        attribute(name = "datevBeraterNummer", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "datev_berater_nummer" }
        }
        attribute(name = "datevMandantNummer", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "datev_mandant_nummer" }
        }
        // Welle V1.4.11 "Reisekostenabrechnung". Nullable FK -> ledger_account -- where an
        // approved reimbursement's EXPENSE-side debit is booked. Part of the GENERIC
        // updateOrganizationSettings write-set, same treatment as eventIncomeAccountId above. See
        // network.lapis.cloud.server.rpc.TravelExpensePostingBridge KDoc for the full booking
        // shape.
        attribute(name = "travelExpenseAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_expense_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // Welle V1.4.11. Nullable, NO default -- see file header addendum above. Settable ONLY
        // via ITravelExpenseService.updateTravelExpenseRates, invisible to the generic update path
        // (same read/write-tier isolation as sepaDebitEnabled, for the opposite reason: a narrower
        // READ gate, not a disclaimer-gated write).
        attribute(name = "travelMileageRatePerKm", type = "BigDecimal") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_mileage_rate_per_km"; "sqlType" to "NUMERIC(10,4)" }
        }
        attribute(name = "travelPerDiemRate", type = "BigDecimal") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_per_diem_rate"; "sqlType" to "NUMERIC(12,2)" }
        }
        // Welle V1.9.122 "Reisekostenabrechnung nach PdV-Formular" (V97__travel_expense_pdv_form.sql).
        // Settable ONLY via ITravelExpenseService.updateTravelExpenseSettings (ADMIN), invisible to the
        // generic update path -- same isolation as travelMileageRatePerKm above. The tier/percentage
        // defaults are the PdV template (PROVISIONAL, not the statutory 14/28 EUR); the mileage rate
        // above deliberately keeps NO default.
        attribute(name = "travelTier1Hours", type = "Int") {
            defaultValue = "8"
            stereotype("Column") { "columnName" to "travel_tier1_hours" }
        }
        attribute(name = "travelTier2Hours", type = "Int") {
            defaultValue = "14"
            stereotype("Column") { "columnName" to "travel_tier2_hours" }
        }
        attribute(name = "travelTier3Hours", type = "Int") {
            defaultValue = "24"
            stereotype("Column") { "columnName" to "travel_tier3_hours" }
        }
        attribute(name = "travelTier1Cents", type = "Int") {
            defaultValue = "600"
            stereotype("Column") { "columnName" to "travel_tier1_cents" }
        }
        attribute(name = "travelTier2Cents", type = "Int") {
            defaultValue = "1200"
            stereotype("Column") { "columnName" to "travel_tier2_cents" }
        }
        attribute(name = "travelTier3Cents", type = "Int") {
            defaultValue = "2800"
            stereotype("Column") { "columnName" to "travel_tier3_cents" }
        }
        attribute(name = "travelBreakfastPct", type = "Int") {
            defaultValue = "20"
            stereotype("Column") { "columnName" to "travel_breakfast_pct" }
        }
        attribute(name = "travelLunchPct", type = "Int") {
            defaultValue = "40"
            stereotype("Column") { "columnName" to "travel_lunch_pct" }
        }
        attribute(name = "travelDinnerPct", type = "Int") {
            defaultValue = "40"
            stereotype("Column") { "columnName" to "travel_dinner_pct" }
        }
        attribute(name = "travelPassengerCentsPerKm", type = "Int") {
            defaultValue = "2"
            stereotype("Column") { "columnName" to "travel_passenger_cents_per_km" }
        }
        // Contact person for travel-expense questions: PERSONAL DATA without an FK to member
        // (DSGVO: erased manually by the administration, see docs/architecture/travel-expenses.adoc).
        attribute(name = "travelContactName", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_contact_name"; "sqlType" to "VARCHAR(120)" }
        }
        attribute(name = "travelContactEmail", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_contact_email"; "sqlType" to "VARCHAR(254)" }
        }
        attribute(name = "travelContactPhone", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_contact_phone"; "sqlType" to "VARCHAR(40)" }
        }
        attribute(name = "travelContactHint", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_contact_hint"; "sqlType" to "VARCHAR(2000)" }
        }
        // V1.9.199 (V114): PLAIN (legacy) or MARKDOWN; set only via updateTravelExpenseSettings.
        attribute(name = "travelContactHintFormat", type = "String") {
            stereotype("Column") { "columnName" to "travel_contact_hint_format"; "sqlType" to "VARCHAR(16)" }
        }
        // Optional account mappings: advance (credit side for an advance already paid) and
        // donation waiver (income account "Aufwandsspenden"). See TravelExpensePostingBridge KDoc.
        attribute(name = "travelAdvanceAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_advance_account_id"; "fkEntity" to "LedgerAccount" }
        }
        attribute(name = "travelDonationWaiverAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_donation_waiver_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // V1.9.325 (V172): refund in LTR -- the switch (default off), the liability booked at approval and the account the liability is settled against.
        attribute(name = "travelLtrPayoutEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "travel_ltr_payout_enabled" }
        }
        attribute(name = "travelLtrPayableAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_ltr_payable_account_id"; "fkEntity" to "LedgerAccount" }
        }
        attribute(name = "travelLtrSettlementAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "travel_ltr_settlement_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale". Nullable FK -> ledger_account --
        // where an approved allowance payment's EXPENSE-side debit is booked. Part of the GENERIC
        // updateOrganizationSettings write-set, same treatment as travelExpenseAccountId above. See
        // network.lapis.cloud.server.rpc.VolunteerAllowancePostingBridge KDoc for the full booking
        // shape.
        attribute(name = "volunteerAllowanceAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "volunteer_allowance_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // Welle V1.4.13 "USt-Voranmeldung (Nachweishilfe)". Opt-in gate, NOT NULL, defaults to
        // FALSE. READ-ONLY-here treatment, same tier as dunningEnabled above -- see file header
        // addendum. Settable ONLY via IVatService.enableVat (disclaimer-acknowledgment)/disableVat.
        attribute(name = "vatEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "vat_enabled" }
        }
        // Welle V1.4.13. Ordinary ADMIN-writable field, NOT NULL, defaults to FALSE -- part of the
        // GENERIC updateOrganizationSettings write-set, same tier as isPoliticalParty. See file
        // header addendum.
        attribute(name = "isKleinunternehmer", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "is_kleinunternehmer" }
        }
        // Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung". Nullable FKs -> ledger_account -- which
        // account a debitor's/kreditor's counter-posting books into (see
        // network.lapis.cloud.server.rpc.OpenItemPostingBridge KDoc "Buchungssaetze"). Part of the
        // GENERIC updateOrganizationSettings write-set, same treatment as travelExpenseAccountId/
        // volunteerAllowanceAccountId above -- see 48-open-item.kuml.kts file header.
        attribute(name = "receivablesAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "receivables_account_id"; "fkEntity" to "LedgerAccount" }
        }
        attribute(name = "payablesAccountId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "payables_account_id"; "fkEntity" to "LedgerAccount" }
        }
        // Welle V1.4.15. Opt-in gate, NOT NULL, defaults to FALSE -- unlike dunningEnabled/
        // vatEnabled this is NOT disclaimer-acknowledgment-gated (see ReceivableDunningService KDoc
        // "drei Sicherungen" for why a disclaimer is not required for this wave's scope), so it IS
        // part of the GENERIC updateOrganizationSettings write-set, same tier as isKleinunternehmer.
        attribute(name = "receivableDunningEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "receivable_dunning_enabled" }
        }
        // Welle V1.9.10 "Mitgliederzahl-Sichtbarkeit" -- explicit opt-out, NOT NULL, defaults to
        // TRUE (unlike every other Boolean flag in this file, which all default to FALSE -- here
        // the pre-existing behaviour "always visible" is the default, so no existing organization
        // sees a behaviour change). ADMIN-only to set, part of the generic
        // updateOrganizationSettings write-set, same tier as politicianRankingEnabled. Controls
        // PublicTransparencyReader.loadStats -- when FALSE, activeMemberCount is not even queried
        // (see PublicLandingHtml/PublicTransparencyHtml renderStats for the rendering side).
        attribute(name = "showPublicMemberCount", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "show_public_member_count" }
        }
        // Welle V1.9.38. IANA zone id, NOT NULL, defaults to 'Europe/Berlin'. NOT part of the generic
        // updateOrganizationSettings write-set -- see file header addendum.
        attribute(name = "timezone", type = "String") {
            defaultValue = "'Europe/Berlin'"
            stereotype("Column") { "columnName" to "timezone"; "sqlType" to "VARCHAR(64)" }
        }
        // Welle V1.9.124 (V99__organization_noise_suppression_default.sql). Instance default of the optional noise suppression in video
        // conferences, NOT NULL, FALSE = off unless a person switches it on. NOT part of the generic updateOrganizationSettings write-set:
        // settable ONLY through IOrganizationSettingsService.updateNoiseSuppressionDefault (ADMIN, audited on change).
        attribute(name = "noiseSuppressionDefault", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "noise_suppression_default" }
        }
        // Welle V1.9.129 (V102__video_overlays.sql). Whether members may lay logos, their name and a frame over their own camera image
        // ("Video-Overlays"), NOT NULL, FALSE = off. NOT part of the generic updateOrganizationSettings write-set: settable ONLY through
        // IOrganizationSettingsService.updateVideoOverlaysOffered (ADMIN, audited on change).
        attribute(name = "videoOverlaysOffered", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "video_overlays_offered" }
        }
        // Welle V1.9.315 (V163__organization_settings_membership_application_enabled.sql). Instance switch of the online membership
        // application ("Mitglied werden"), NOT NULL, TRUE = today's behaviour. NOT part of the generic updateOrganizationSettings write-set:
        // settable ONLY through IOrganizationSettingsService.updateMembershipApplicationEnabled (ADMIN, audited on change).
        attribute(name = "membershipApplicationEnabled", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "membership_application_enabled" }
        }
        // Welle V1.9.332 (V176__organization_mail_language.sql). Language code of the instance's single-language mails (one of the eight
        // supported codes, validated in the service, no CHECK), NOT NULL, 'de' = today's behaviour. NOT part of the generic
        // updateOrganizationSettings write-set: settable ONLY through IOrganizationSettingsService.updateMailLanguage (ADMIN, audited on change).
        attribute(name = "mailLanguage", type = "String") {
            defaultValue = "'de'"
            stereotype("Column") { "columnName" to "mail_language"; "sqlType" to "VARCHAR(8)" }
        }
        // Welle V1.9.342 (V177__content_translation.sql). Source language of the instance's public content (one of the eight supported codes),
        // NOT NULL, 'de' = today's behaviour. NOT part of the generic updateOrganizationSettings write-set; no setter in V1.9.342 (the UI wave adds it).
        attribute(name = "contentLanguage", type = "String") {
            defaultValue = "'de'"
            stereotype("Column") { "columnName" to "content_language"; "sqlType" to "VARCHAR(8)" }
        }
        // Welle V1.9.344 (V178__organization_translation_switch.sql). The instance switch of the just-in-time translation (NOT NULL, FALSE = off).
        // NOT part of the generic updateOrganizationSettings write-set: settable ONLY through IOrganizationSettingsService.updateTranslationEnabled
        // (ADMIN, audited on change); forced to FALSE on every restore.
        attribute(name = "translationEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "translation_enabled" }
        }
        // Welle V1.9.346 (V180__auction_translation.sql). Separate instance switch for the translation of AUCTION texts (members only, trade relevant).
        // NOT part of the generic write-set: to be settable ONLY through IOrganizationSettingsService.updateAuctionTranslationEnabled (NOT YET BUILT; ADMIN, audited);
        // forced to FALSE on every restore.
        attribute(name = "auctionTranslationEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "auction_translation_enabled" }
        }
        // Welle V1.9.347 (V181__carpool_translation.sql). Separate instance switch for the translation of the `notes` of CARPOOL trips (members only).
        // Effective only together with translationEnabled. NOT part of the generic write-set: settable ONLY through
        // IOrganizationSettingsService.updateCarpoolTranslationEnabled (ADMIN, audited); forced to FALSE on every restore.
        attribute(name = "carpoolTranslationEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "carpool_translation_enabled" }
        }
        // Welle V1.9.372 (V189__meeting_series.sql). Instance switch of the meeting series (default off). NOT part of the generic write-set: settable ONLY
        // through IOrganizationSettingsService.updateMeetingSeriesEnabled (ADMIN, audited); forced to FALSE on every restore.
        attribute(name = "meetingSeriesEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "meeting_series_enabled" }
        }
        // Welle V1.9.379 (V195__push_core.sql). Instance switch of the push notifications (default off). NOT part of the generic write-set: written
        // ONLY by PushEnabledSwitch (ADMIN, audited on change); forced to FALSE on every restore.
        // Welle V1.9.396 (V200): instance switches of the decision notices and the appointment reminders (written by NotificationSwitch).
        attribute(name = "decisionNoticesEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "decision_notices_enabled" }
        }
        attribute(name = "appointmentRemindersEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "appointment_reminders_enabled" }
        }
        // Welle V1.9.399 (V204): last day of the closed fiscal years (NULL = none closed). Written ONLY by the fiscal-year close workflow.
        attribute(name = "fiscalLockedThrough", type = "LocalDate") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "fiscal_locked_through" }
        }
        // Welle V1.9.400 (V205): instance switch of the annual collective donation receipts (written ONLY by CollectiveReceiptSwitch).
        attribute(name = "collectiveReceiptsEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "collective_receipts_enabled" }
        }
        attribute(name = "pushEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "push_enabled" }
        }
        // Welle V1.9.380 (V196__group_chat.sql). Instance switch of the group chats (default off). NOT part of the generic write-set: written ONLY by
        // GroupChatSwitch (ADMIN, audited on change); forced to FALSE on every restore.
        attribute(name = "groupChatEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "group_chat_enabled" }
        }
        // Welle V1.9.374 (V190__meeting_invitation_mail.sql). Instance switch of the invitation mail (default off) plus the acknowledgement that the statute
        // allows an invitation by e-mail (time, member). NOT part of the generic write-set: written ONLY by MeetingInvitationMailSwitch; a restore forces
        // the switch to FALSE. The member reference is a plain UUID column (no Member stub in this model).
        attribute(name = "meetingInvitationMailEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "meeting_invitation_mail_enabled" }
        }
        attribute(name = "meetingInvitationStatuteAckAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "meeting_invitation_statute_ack_at" }
        }
        attribute(name = "meetingInvitationStatuteAckBy", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "meeting_invitation_statute_ack_by" }
        }
        // Welle V1.9.378 (V194__member_invitation_mail_consent.sql). "Mail invitations only with a recorded consent" (default on) and "online
        // consents count" (default off). NOT part of the generic write-set: written ONLY by InvitationConsentSwitch, forced on restore.
        attribute(name = "meetingInvitationConsentRequired", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "meeting_invitation_consent_required" }
        }
        attribute(name = "meetingInvitationConsentOnlineAccepted", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "meeting_invitation_consent_online_accepted" }
        }
        // Welle V1.9.143 (V106__pulpit_recording.sql). The instance switch of the optional pulpit recording in the encounter space (NOT NULL,
        // FALSE = off), the version of the operator notice the admin acknowledged when switching it on (NULL until then) and whether the
        // pulpit has to confirm before a recording starts (NOT NULL, TRUE). All three are NOT part of the generic updateOrganizationSettings
        // write-set: settable ONLY through IOrganizationSettingsService.updatePulpitRecordingEnabled / updatePulpitRecordingRequireConfirmation
        // (ADMIN, audited on change).
        attribute(name = "pulpitRecordingEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "pulpit_recording_enabled" }
        }
        attribute(name = "pulpitRecordingNoticeVersion", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pulpit_recording_notice_version"; "sqlType" to "VARCHAR(16)" }
        }
        attribute(name = "pulpitRecordingRequireConfirmation", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "pulpit_recording_require_confirmation" }
        }
        // Welle V1.9.144 (V107__member_finder.sql). The instance switch of the optional member finder (NOT NULL, FALSE = off) and the version of the
        // operator notice the admin acknowledged when switching it on (NULL until then). Both are NOT part of the generic
        // updateOrganizationSettings write-set: settable ONLY through IOrganizationSettingsService.updateMemberFinderEnabled (ADMIN, audited).
        attribute(name = "memberFinderEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "member_finder_enabled" }
        }
        attribute(name = "memberFinderNoticeVersion", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "member_finder_notice_version"; "sqlType" to "VARCHAR(16)" }
        }
        // Welle V1.9.156 (V110__event_capture.sql). The instance switch "recording and live streaming in event rooms" (NOT NULL, FALSE = off) and the
        // version of the operator notice the admin acknowledged when switching it on (NULL until then). Both are NOT part of the generic
        // updateOrganizationSettings write-set: settable ONLY through IOrganizationSettingsService.updateEventCaptureEnabled (ADMIN, audited).
        attribute(name = "eventCaptureEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "event_capture_enabled" }
        }
        attribute(name = "eventCaptureNoticeVersion", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "event_capture_notice_version"; "sqlType" to "VARCHAR(16)" }
        }
        // Welle V1.9.201 "Ausschreibungen" (V115__tenders.sql). The bid visibility a new tender is pre-filled with (HIDDEN_UNTIL_DEADLINE | OPEN |
        // OWN_ONLY), NOT NULL, default HIDDEN_UNTIL_DEADLINE. NOT part of the generic updateOrganizationSettings write-set: settable ONLY through
        // IOrganizationSettingsService.updateTenderDefaultVisibility (ADMIN, audited on change). A published tender keeps its own visibility.
        attribute(name = "tenderDefaultVisibility", type = "String") {
            defaultValue = "HIDDEN_UNTIL_DEADLINE"
            stereotype("Column") { "columnName" to "tender_default_visibility"; "sqlType" to "VARCHAR(21)" }
        }
        // Welle V1.9.240 "Protokoll fertigstellen" (V130__meeting_protocol_versions.sql). How a finalised Protokoll is confirmed
        // (APP_CONFIRMATION | PLATFORM_SEAL | QES), NOT NULL, default APP_CONFIRMATION. Only APP_CONFIRMATION is ever used; the other two are hooks.
        // NOT part of the generic updateOrganizationSettings write-set and not in OrganizationSettingsDto.
        attribute(name = "protocolConfirmationMode", type = "String") {
            defaultValue = "APP_CONFIRMATION"
            stereotype("Column") { "columnName" to "protocol_confirmation_mode"; "sqlType" to "VARCHAR(16)" }
        }
        // Welle V1.9.244 "Partnerserver P1" (V131__partner_server_feed.sql). Whether OUR partner list is left out of our public partner feed
        // (NOT NULL, FALSE) and the stable public id of THIS server in that feed (NULL until the first feed request creates it). Both are NOT
        // part of the generic updateOrganizationSettings write-set and not in OrganizationSettingsDto: written ONLY by PartnerServerStore.
        attribute(name = "partnerListHidden", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "partner_list_hidden" }
        }
        attribute(name = "partnerServerId", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "partner_server_id" }
        }
        // Welle V1.9.245 "Partnerserver P2" (V132__partner_recursion.sql). The recursion switch (default TRUE), the number of additional levels
        // (1..3, default 2, CHECK in V132) and the bookkeeping of the last run. NOT part of the generic update write-set and not in
        // OrganizationSettingsDto: written ONLY by PartnerDiscoveryStore.
        attribute(name = "partnerRecursionEnabled", type = "Boolean") {
            defaultValue = "TRUE"
            stereotype("Column") { "columnName" to "partner_recursion_enabled" }
        }
        attribute(name = "partnerRecursionDepth", type = "Int") {
            defaultValue = "2"
            stereotype("Column") { "columnName" to "partner_recursion_depth"; "sqlType" to "SMALLINT" }
        }
        // V1.9.311 "Mitfahrzentrale-Foederation" W1 (V159): instance switch (default FALSE) and hop limit (1..3, default 2). NOT part of the generic
        // update write set and NOT in OrganizationSettingsDto/Input; written ONLY by CarpoolFederationStore (via IPartnerServerService).
        attribute(name = "carpoolFederationEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "carpool_federation_enabled" }
        }
        attribute(name = "carpoolFederationHopLimit", type = "Int") {
            defaultValue = "2"
            stereotype("Column") { "columnName" to "carpool_federation_hop_limit"; "sqlType" to "SMALLINT" }
        }
        // V1.9.322 (V169, Fiat wave c): instance switch (default FALSE) and hop limit (1..2, default 1) of the auction hint exchange. NOT part of the generic
        // update write set and NOT in OrganizationSettingsDto/Input; written ONLY by AuctionFederationStore (via IPartnerServerService).
        attribute(name = "auctionFederationEnabled", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "auction_federation_enabled" }
        }
        attribute(name = "auctionFederationHopLimit", type = "Int") {
            defaultValue = "1"
            stereotype("Column") { "columnName" to "auction_federation_hop_limit"; "sqlType" to "SMALLINT" }
        }
        attribute(name = "partnerRecursionLastRunAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "partner_recursion_last_run_at" }
        }
        attribute(name = "partnerRecursionLastSummary", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "partner_recursion_last_summary"; "sqlType" to "VARCHAR(2000)" }
        }
        // Welle V1.9.246 "Aktionen A1" (V133__activism_actions.sql). Whether an action idea needs a second person's approval (default FALSE) and the
        // country whose notice texts are shown (default DE). NOT part of the generic update write-set and not in OrganizationSettingsDto: written
        // ONLY by ActivismStore.
        attribute(name = "activismReviewRequired", type = "Boolean") {
            defaultValue = "FALSE"
            stereotype("Column") { "columnName" to "activism_review_required" }
        }
        attribute(name = "activismNoticeCountry", type = "String") {
            defaultValue = "DE"
            stereotype("Column") { "columnName" to "activism_notice_country"; "sqlType" to "VARCHAR(2)" }
        }
        // Welle V1.9.357 (V184__partner_server_country.sql). The organisation's country (ISO 3166-1 alpha-2 or XK), a public self-declaration sent to
        // partner servers. NOT derived from the postal address. NOT part of the generic write-set: settable ONLY through
        // IOrganizationSettingsService.updateOrganizationCountryCode (ADMIN, audited on change).
        attribute(name = "countryCode", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "country_code"; "sqlType" to "VARCHAR(2)" }
        }
        // Welle V1.9.255 "Pausenbild und Pausenmusik" (V135__conference_pause_media.sql). The stored pause picture (<key>.png) and pause music
        // (<key>.m4a) the server sends to the stream targets while the room pause holds the stream. All NULL = built-in default picture, no music.
        // NOT part of the generic update write-set: written ONLY by PauseMediaStore / PauseMediaRoutes.
        attribute(name = "pauseImageKey", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pause_image_key" }
        }
        attribute(name = "pauseImageUpdatedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pause_image_updated_at" }
        }
        attribute(name = "pauseMusicKey", type = "UUID") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pause_music_key" }
        }
        attribute(name = "pauseMusicLabel", type = "String") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pause_music_label"; "sqlType" to "VARCHAR(80)" }
        }
        attribute(name = "pauseMusicDurationSeconds", type = "Int") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pause_music_duration_seconds"; "sqlType" to "SMALLINT" }
        }
        attribute(name = "pauseMusicUpdatedAt", type = "LocalDateTime") {
            multiplicity = Multiplicity(0, 1)
            stereotype("Column") { "columnName" to "pause_music_updated_at" }
        }
        // Welle V1.9.262 (V138__organization_broadcast_view_default.sql). Organisation default of the recording/stream view, NOT NULL,
        // RASTER | SPEAKER, default RASTER. Copied into conference_room.broadcast_view only at room creation. NOT part of the generic write-set.
        attribute(name = "conferenceBroadcastViewDefault", type = "String") {
            defaultValue = "RASTER"
            stereotype("Column") { "columnName" to "conference_broadcast_view_default"; "sqlType" to "VARCHAR(7)" }
        }
    }
}
