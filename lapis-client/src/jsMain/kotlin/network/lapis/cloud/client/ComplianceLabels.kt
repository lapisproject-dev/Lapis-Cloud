package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.AvvStatus
import network.lapis.cloud.shared.domain.BackupOperationStatus
import network.lapis.cloud.shared.domain.BackupOperationType
import network.lapis.cloud.shared.domain.BoardChangeType
import network.lapis.cloud.shared.domain.BreachDeadlineStatus
import network.lapis.cloud.shared.domain.BreachStatus
import network.lapis.cloud.shared.domain.DpiaRiskBand
import network.lapis.cloud.shared.domain.DsfaStatus
import network.lapis.cloud.shared.domain.DsgvoAuditAction
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.ErasureStatus
import network.lapis.cloud.shared.domain.RiskLevel
import network.lapis.cloud.shared.domain.TomCategory

// Compliance UI wave -- shared German label/badge-color tables for enums used by more than one
// Compliance screen, mirroring `AccountingLabels.kt`'s exact shape (label function + color function
// per enum, no inline `when` blocks duplicated per screen). Design decision D12 is the binding
// source for every color assignment in this file -- see the approved design document's consolidated
// table for the full cross-screen rationale (Bootstrap's 8-hue ceiling, hue reuse across enums
// explicitly sanctioned by `StatusBadge.kt`'s own KDoc since every badge always also carries text).
//
// `AuditAction`/`AuditEntityType` (screen 1, `AuditLogScreen.kt`), `BackupOperationType`/
// `BackupOperationStatus` (screen 2, `BackupScreen.kt`), `AvvStatus`/`TomCategory`/`DsfaStatus`/
// `BreachStatus`/`BreachDeadlineStatus`/`DpiaRiskBand`/`RiskLevel` (screen 3, `DsgvoComplianceScreen.kt`),
// and `ErasureStatus`/`ErasureMode`/`DsgvoAuditAction` (screen 4, `DsgvoRightsScreen.kt`) are added so
// far -- this file's remaining enum from D12's table (`BoardChangeType`) belongs to screen 5, built by
// the next agent in this wave's implementation sequence, who adds its own section to this same file
// rather than inventing a parallel one.

/**
 * D12: `statusBadge` grammar (filled, per `StatusBadge.kt`) -- `AuditAction` is the *kind* of write
 * that happened to an entity at a specific point in its lifecycle (CREATE -> possibly UPDATE ->
 * possibly POST), not a fixed classification of the entity itself.
 */
fun auditActionLabel(action: AuditAction): String =
    when (action) {
        AuditAction.CREATE -> gettext("Erstellt")
        AuditAction.UPDATE -> gettext("Geändert")
        AuditAction.POST -> gettext("Gebucht")
        AuditAction.DEADLINE_CHANGED -> gettext("Frist geändert")
        AuditAction.AUTO_CLOSED -> gettext("Automatisch geschlossen")
        // VOID (Security-Fund, Welle V1.4.12) -- first writer is
        // VolunteerAllowanceService.voidPaperDeclaration, a hard-delete of a mistakenly recorded
        // ON_PAPER declaration; see AuditAction.VOID KDoc.
        AuditAction.VOID -> gettext("Zurückgenommen")
    }

fun auditActionColor(action: AuditAction): String =
    when (action) {
        AuditAction.CREATE -> "info"
        AuditAction.UPDATE -> "secondary"
        AuditAction.POST -> "success"
        // Same "irreversible/destructive" hue as revoke-style actions elsewhere in this app
        // (e.g. apiKeyRevokeConfirmDialog's DANGER button) -- a VOID hard-deletes the underlying row.
        AuditAction.VOID -> "danger"
        AuditAction.DEADLINE_CHANGED -> "secondary"
        AuditAction.AUTO_CLOSED -> "success"
    }

/**
 * D12: `typeBadge` grammar (outline, per `StatusBadge.kt`) -- `AuditEntityType` is a fixed
 * classification of which entity kind an audit-log row covers, not a lifecycle status.
 */
fun auditEntityTypeLabel(entityType: AuditEntityType): String =
    when (entityType) {
        AuditEntityType.JOURNAL_ENTRY -> gettext("Buchung")
        AuditEntityType.PARTY_DONATION_VERDICT -> gettext("Spendenprüfung")
        AuditEntityType.RESOLUTION -> gettext("Beschluss")
        AuditEntityType.BOARD_MEMBERSHIP -> gettext("Vorstandsmitgliedschaft")
        // V1.0 Videokonferenzen, Wave 2 "Aufzeichnung" -- "Aufzeichnung" is the ONLY term used
        // across badge/banner/dialog/Lobby for this concept, see the Wave 2 design review's D15
        // "Terminology lock".
        AuditEntityType.CONFERENCE_RECORDING -> gettext("Aufzeichnung")
        // V1.0 Videokonferenzen, Wave 3 "Externes Streaming" -- "Live-Stream"/"Streaming-Ziel" are
        // the SAME terms the Wave 3 design review's D3/D9 use throughout the badge/dialog/Lobby
        // surfaces, same "one term, everywhere" discipline as Wave 2's D15.
        AuditEntityType.CONFERENCE_STREAM -> gettext("Live-Stream")
        AuditEntityType.CONFERENCE_STREAM_DESTINATION -> gettext("Streaming-Ziel")
        // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt" -- "Gastzugang" is the ONLY term
        // used for the per-room federation-guest-access capability across badge/button/dialog/
        // invite, see the Wave 5 design review's D2 "Terminology lock".
        AuditEntityType.CONFERENCE_ROOM -> gettext("Gastzugang")
        // Soziales Netzwerk, Welle V1.1.5 -- "Beitrag" ist der Begriff, den `SocialNetworkScreen.kt`
        // durchgängig für einen `SocialPost` verwendet ("Beitrag verfassen"/"Beitrag melden"...).
        AuditEntityType.SOCIAL_POST -> gettext("Beitrag")
        // Zahlungsverkehr, Welle V1.2.1, Security Round 1 (2026-08-19, MAJOR-2) -- eine Änderung der
        // Zahlungs-Konto-Zuordnung (`paymentBankAccountId`/`paymentFeeAccountId`/
        // `contributionIncomeAccountId`), die entscheidet, wohin jeder künftige Mitgliedsbeitrag
        // gebucht wird -- siehe `OrganizationSettingsService.updateOrganizationSettings` KDoc.
        AuditEntityType.ORGANIZATION_SETTINGS -> gettext("Organisationseinstellungen")
        // Zahlungsverkehr, Welle V1.2.2 "SEPA-Lastschriftmandate" -- "SEPA-Mandat"/"SEPA-Lastschriftlauf"
        // sind die Begriffe, die SepaMandateScreen.kt/SepaBatchScreen.kt durchgängig verwenden.
        AuditEntityType.SEPA_MANDATE -> gettext("SEPA-Mandat")
        AuditEntityType.SEPA_DEBIT_BATCH -> gettext("SEPA-Lastschriftlauf")
        // Zahlungsverkehr, Welle V1.2.7 "Automatisiertes Mahnwesen" -- "Mahnung" ist der Begriff,
        // den ein künftiges MahnwesenScreen.kt konsistent zu SepaMandateScreen.kt/SepaBatchScreen.kt
        // verwenden soll.
        AuditEntityType.DUNNING_NOTICE -> gettext("Mahnung")
        // Welle V1.2.12 "Mitgliederverwaltung" -- "Mitglied" ist der Begriff, den
        // MemberAdministrationScreen.kt durchgängig für einen Roster-Eintrag verwendet.
        AuditEntityType.MEMBER -> gettext("Mitglied")
        // Welle V1.2.8 "PSP-Checkout (Stripe)" (GitHub Issue #6) -- "Zahlungseingang" is the term
        // `PaymentTransactionsScreen.kt` uses throughout for a `payment_transaction` row.
        AuditEntityType.PAYMENT_TRANSACTION -> gettext("Zahlungseingang")
        // Welle V1.3.1 "API-Fundament, lesend" -- "API-Schlüssel" is the term `ApiKeysScreen.kt`
        // uses throughout for an `api_key` row.
        AuditEntityType.API_KEY -> gettext("API-Schlüssel")
        // Welle V1.3.2 "Webhooks" (ausgehend) -- "Webhook-Endpunkt" is the term `ApiKeysScreen.kt`/
        // `WebhookDeliveryLogPanel.kt` use throughout (D9 terminology lock: "Endpunkt" statt
        // "Endpoint").
        AuditEntityType.WEBHOOK_ENDPOINT -> gettext("Webhook-Endpunkt")
        // Welle V1.4.5.1 "Kontoauszugs-Import" -- "Kontoauszugs-Import" is the term
        // `docs/architecture/bank-statement-import.adoc` uses throughout for a
        // `bank_statement_import` row; no dedicated screen exists yet this wave (backend-only,
        // same posture API_KEY/WEBHOOK_ENDPOINT already establish for their own waves).
        AuditEntityType.BANK_STATEMENT_IMPORT -> gettext("Kontoauszugs-Import")
        // Welle V1.4.5.3 "lexoffice-Live-Anbindung" -- "Buchhaltungs-Export-Verbindung" is the term
        // AccountingExportScreen.kt uses throughout for the accounting_export_connection row.
        AuditEntityType.ACCOUNTING_EXPORT_CONNECTION -> gettext("Buchhaltungs-Export-Verbindung")
        // Security review Runde 3, Befund 4 (Fund 2026-09-07) -- "Buchhaltungs-Export-Lauf" for a
        // startExport/abortRun/retryFailed lifecycle event, "Buchhaltungs-Export-Zuordnung" for a
        // mapAccount event; both match ACCOUNTING_EXPORT_CONNECTION's "Buchhaltungs-Export-*" prefix
        // above so the three read as one family of entries on this screen.
        AuditEntityType.ACCOUNTING_EXPORT_RUN -> gettext("Buchhaltungs-Export-Lauf")
        AuditEntityType.ACCOUNTING_EXPORT_MAPPING -> gettext("Buchhaltungs-Export-Zuordnung")
        // Welle V1.4.10 "Beitragsvergünstigungen" -- "Beitragsvergünstigung" is the term a future
        // ContributionReliefQueueScreen.kt would use throughout for a `contribution_relief_request`
        // row; no dedicated screen exists yet this wave (backend-only, same posture
        // BANK_STATEMENT_IMPORT/ACCOUNTING_EXPORT_CONNECTION already establish for their own waves).
        AuditEntityType.CONTRIBUTION_RELIEF_REQUEST -> gettext("Beitragsvergünstigung")
        // Welle V1.4.11 "Reisekostenabrechnung für Vorstand und Funktionsträger" -- "Reisekosten"
        // is the term `TravelExpenseScreen.kt`/`TravelExpenseApprovalsScreen.kt` use throughout
        // for a `travel_expense_report` row.
        AuditEntityType.TRAVEL_EXPENSE_REPORT -> gettext("Reisekosten")
        // Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale" -- "Ehrenamtspauschale" is the term
        // `VolunteerAllowanceScreen.kt`/`VolunteerAllowanceApprovalsScreen.kt` use throughout for a
        // `volunteer_allowance_payment` row; "Ehrenamtspauschalen-Erklärung" for the self-declaration.
        AuditEntityType.VOLUNTEER_ALLOWANCE_PAYMENT -> gettext("Ehrenamtspauschale")
        AuditEntityType.VOLUNTEER_DECLARATION -> gettext("Ehrenamtspauschalen-Erklärung")
        // Welle V1.4.14 "Mehrere Bankkonten" -- "Bankkonto" is the term a future
        // BankAccountsScreen.kt would use throughout for a `bank_account` row; no dedicated screen
        // exists yet this wave (backend-only, same posture BANK_STATEMENT_IMPORT/
        // ACCOUNTING_EXPORT_CONNECTION already establish for their own waves).
        AuditEntityType.BANK_ACCOUNT -> gettext("Bankkonto")
        // Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung" -- "Offener Posten"/"Verrechnung"/
        // "Mahnung (Debitor)" are the terms a future OpenItemsScreen.kt would use throughout;
        // "Mahnung (Debitor)" is deliberately distinct from DUNNING_NOTICE's plain "Mahnung" above
        // -- two structurally independent dunning domains, see ReceivableDunningService KDoc.
        AuditEntityType.OPEN_ITEM -> gettext("Offener Posten")
        AuditEntityType.OPEN_ITEM_NETTING -> gettext("Verrechnung")
        AuditEntityType.RECEIVABLE_DUNNING_NOTICE -> gettext("Mahnung (Debitor)")
        // Welle V1.9.1 "Zugriffsrechte für Dokumente und Ordner" -- "Dokument"/"Dokumentordner" sind
        // die Begriffe, die DocumentsScreen.kt bereits durchgängig verwendet.
        AuditEntityType.DOCUMENT -> gettext("Dokument")
        AuditEntityType.DOCUMENT_FOLDER -> gettext("Dokumentordner")
        // Welle V1.4.34 "Nachrichten-/Artikel-Modul mit redaktionellem Workflow"
        AuditEntityType.ARTICLE -> gettext("Artikel")
        // Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)"
        AuditEntityType.REGIONAL_CHAPTER -> gettext("Landesverband")
        AuditEntityType.REGIONAL_CHAPTER_OFFICER -> gettext("Landesvorstand-Zugriff")
        // Welle V1.9.18 "Verwaltung der Mitgliedschaftsstufen"
        AuditEntityType.MEMBERSHIP_TIER -> gettext("Mitgliedschaftsstufe")
        // Welle V1.9.30 "Umfragen auf LTR-Basis"
        AuditEntityType.POLL -> gettext("Umfrage")
        // Welle V1.9.61 "Begegnungsraum"
        AuditEntityType.ENCOUNTER_SPACE -> gettext("Begegnungsraum")
        // Welle V1.9.82 "Veranstaltungs-Feed, Archiv und Import"
        AuditEntityType.EVENT -> gettext("Veranstaltung")
        AuditEntityType.EVENT_IMPORT -> gettext("Veranstaltungsimport")
        // Welle V1.9.102 "Gremien, Welle B"
        AuditEntityType.COMMITTEE_MEMBERSHIP -> gettext("Gremienmitgliedschaft")
        AuditEntityType.ARTICLE_IMPORT -> gettext("Artikelimport")
        // Welle V1.9.106 "Artikel-Import, Nachbesserung"
        AuditEntityType.ARTICLE_BULK_APPROVED -> gettext("Sammelfreigabe von Artikeln")
        AuditEntityType.ARTICLE_IMPORT_IMAGES_APPLIED -> gettext("Bilder-Import für Artikel")
        // Welle V1.9.111 "Dynamische Mailinglisten"
        AuditEntityType.MAILING_LIST -> gettext("Mailingliste")
        AuditEntityType.MAILING_MESSAGE -> gettext("Mailing-Versand")
        AuditEntityType.COMMITTEE -> gettext("Gremium")
        // Welle V1.9.123 "SEPA-Überweisungsdatei fuer Reisekosten" -- one entry per generated pain.001 file.
        AuditEntityType.TRAVEL_EXPENSE_SEPA_BATCH -> gettext("SEPA-Überweisungsdatei")
        // Welle V1.9.125 "Mitfahrten" -- one entry per request, invitation, confirmation, decline and withdrawal (ids and status only).
        AuditEntityType.CARPOOL_PARTICIPATION -> gettext("Mitfahrt")
        // Welle V1.9.129 "Video-Overlays" -- one entry per upload, rename, move and removal of a library element.
        AuditEntityType.VIDEO_OVERLAY -> gettext("Video-Overlay")
        AuditEntityType.AGREEMENT_TEXT -> gettext("Vertragstext")
        // V1.9.143 -- start, stop, automatic stop and deletion of a pulpit recording; the entry names no participant.
        AuditEntityType.PULPIT_RECORDING -> gettext("Kanzel-Aufzeichnung")
        // V1.9.156 -- the release of recording / live streaming of one event; the entry names no participant.
        AuditEntityType.EVENT_CAPTURE -> gettext("Aufzeichnung (Veranstaltung)")
        // V1.9.199 -- upload, rename and removal of an organisation-wide travel-expense document; the entry never carries the file.
        AuditEntityType.TRAVEL_EXPENSE_DOCUMENT -> gettext("Reisekosten-Unterlage")
        // V1.9.201 -- publication, award motion, award, acceptance and cancellation of a tender; the entry carries no text, name or price.
        AuditEntityType.TENDER -> gettext("Ausschreibung")
        // V1.9.204 -- one entry per CSV export of an event's registrations; row count and format only.
        AuditEntityType.EVENT_REGISTRATION_EXPORT -> gettext("Export der Anmeldungen")
        // V1.9.222 -- a picture added to / removed from the gallery of a crowdfunding project or an auction.
        AuditEntityType.ATTACHED_IMAGE -> gettext("Galeriebild")
        // V1.9.225 -- a value of the party report entered, changed or removed (also by Excel import), and the hint of a position.
        AuditEntityType.PARTG_REPORT_SHEET -> gettext("Rechenschaftsbericht (Wert)")
        AuditEntityType.PARTG_REPORT_POSITION -> gettext("Rechenschaftsbericht (Positionshinweis)")
        // V1.9.226 -- a LupaBB sync run (counters only) and the stored LupaBB credentials (never a value).
        AuditEntityType.LUPABB_SYNC_RUN -> gettext("LupaBB-Abgleich (Lauf)")
        AuditEntityType.LUPABB_SYNC_CONFIG -> gettext("LupaBB-Zugangsdaten")
        // V1.9.227 -- the link between a Sitzung and the Veranstaltung announcing it.
        AuditEntityType.MEETING_EVENT_LINK -> gettext("Sitzung und Veranstaltung (Verknüpfung)")
        AuditEntityType.MEETING_SESSION -> gettext("Sitzung im Konferenzraum")
        AuditEntityType.DIRECT_MESSAGE_GROUP_SEND -> gettext("Gruppennachricht")
        AuditEntityType.PARTNER_SERVER -> gettext("Partnerserver")
        AuditEntityType.FEDERATION_RELATIONSHIP -> gettext("Server-Verbindung")
        AuditEntityType.TRUST_ANCHOR_SIGNING_KEY -> gettext("Signaturschlüssel des Vertrauensankers")
        AuditEntityType.TRUST_ANCHOR_POOL_MEMBER -> gettext("Vom Vertrauensanker bestätigter Server")
        AuditEntityType.TRUSTED_EXTERNAL_ANCHOR -> gettext("Anerkannter Vertrauensanker")
        AuditEntityType.PARTNER_BLOCKLIST -> gettext("Partnerserver-Sperrliste")
        AuditEntityType.ACTIVISM_ACTION -> gettext("Aktion")
        AuditEntityType.ACTIVISM_CONTRIBUTION -> gettext("Aktionsbeitrag")
        AuditEntityType.ACTIVISM_REPORT -> gettext("Meldung zu einer Aktion")
        AuditEntityType.ACTIVISM_SETTINGS -> gettext("Einstellungen der Aktionen")
        // V1.9.256 -- one export of the report draft (PDF or Excel); counters only.
        AuditEntityType.PARTG_REPORT_EXPORT -> gettext("Export Rechenschaftsbericht (Entwurf)")
        // V1.9.269 -- the separate statements and the notes of the report draft; counters and codes only.
        AuditEntityType.PARTG_REPORT_ANNEX -> gettext("Rechenschaftsbericht: Ausweise")
        AuditEntityType.PARTG_REPORT_NOTES -> gettext("Rechenschaftsbericht: Erläuterungen")
        AuditEntityType.PARTG_ACCOUNT_MAPPING -> gettext("Rechenschaftsbericht: Kontenzuordnung")
        AuditEntityType.PARTG_UNIT_MODE -> gettext("Rechenschaftsbericht: Buchführung der Einheit")
        AuditEntityType.REGIONAL_CHAPTER_TREASURER -> gettext("Kassenwart der Gliederung")
        AuditEntityType.PARTG_INTRA_TRANSFER -> gettext("Rechenschaftsbericht: Übertragung zwischen Gliederungen")
        AuditEntityType.PARTG_DONOR_COMBINATION -> gettext("Rechenschaftsbericht: Zusammenführung von Großspendern")
        AuditEntityType.PARTG_REPORT_VERSION -> gettext("Rechenschaftsbericht: Version")
        AuditEntityType.PARTG_REPORT_DECLARATION -> gettext("Rechenschaftsbericht: Versicherung")
        AuditEntityType.PARTG_REPORT_DEADLINE -> gettext("Rechenschaftsbericht: Frist")
        AuditEntityType.PARTG_LARGE_DONOR_PROPOSAL -> gettext("Rechenschaftsbericht: Vorschlag für Ausweis B übernommen")
        // V1.9.297 -- one entry per create, edit, withdrawal, boost, pin, unpin and removal; the entry never carries a title or a text.
        AuditEntityType.BULLETIN_NOTICE -> gettext("Aushang")
        // V1.9.304 -- one entry per start and per end of a room poll; the entry never carries the question or an option text.
        AuditEntityType.CONFERENCE_ROOM_POLL -> gettext("Umfrage im Videoraum")
        // V1.9.310 (R6b) -- invitation, code, session and reading of an auditor without an account; the entry never carries a code, a token or an address.
        AuditEntityType.PARTG_REVIEWER_ACCESS -> gettext("Rechenschaftsbericht: Lesezugang für die Prüfung")
        // V1.9.311 -- the owner of a trip gave or withdrew the consent to pass a short hint to partner organisations.
        AuditEntityType.CARPOOL_FEDERATION_OPT_IN -> gettext("Mitfahrzentrale: Weitergabe an Partnerorganisationen")
        // V1.9.312 -- a partner server fetched the short hints; the entry carries the number of hints only.
        AuditEntityType.CARPOOL_FEDERATION_FEED -> gettext("Mitfahr-Kurzhinweise abgerufen")
        // V1.9.316 -- the rules of the LTR recognition for Sitzungen (proposal, confirmation, withdrawal, switch-off) and the settlement of one Sitzung.
        AuditEntityType.MEETING_REWARD_POLICY -> gettext("LTR-Anerkennung (Ordnung)")
        AuditEntityType.MEETING_REWARD_SETTLEMENT -> gettext("LTR-Anerkennung (Abrechnung)")
        // V1.9.320 -- an auction in Euro with direct payment (create, award, confirmations); the entry carries no amount and no payment data.
        AuditEntityType.AUCTION -> gettext("Auktion in Euro")
        // V1.9.322 -- a partner pulled the auction hint feed (counts only).
        AuditEntityType.AUCTION_FEDERATION_FEED -> gettext("Auktionshinweise abgerufen")
        // V1.9.324 -- a manually confirmed gold rate for a reference date, and a donation conversion at such a rate.
        AuditEntityType.PRICE_ORACLE_REFERENCE_RATE -> gettext("Stichtagskurs bestätigt")
        AuditEntityType.PRICE_ORACLE_CONVERSION -> gettext("Spendenumrechnung zum Stichtag")
        // V1.9.325 -- a travel expense refund credited in LTR (or its reversal).
        AuditEntityType.TRAVEL_EXPENSE_LTR_PAYOUT -> gettext("Reisekostenerstattung in LTR")
        // V1.9.328 -- a donation row created on its first conversion.
        AuditEntityType.DONATION -> gettext("Spende")
        // V1.9.347 -- the author of a trip gave or withdrew the consent to the machine translation of the note; the entry never carries a text.
        AuditEntityType.CARPOOL_TRANSLATION_CONSENT -> gettext("Mitfahrzentrale: automatische Übersetzung der Notiz")
        AuditEntityType.MEETING -> gettext("Sitzung")
        AuditEntityType.MEETING_SERIES -> gettext("Sitzungsreihe")
        AuditEntityType.MEETING_INVITATION -> gettext("Sitzungseinladung")
        AuditEntityType.MEETING_MINORITY_REQUEST -> gettext("Minderheitsverlangen")
        AuditEntityType.MEMBER_INVITATION_CONSENT -> gettext("Einwilligung in E-Mail-Einladungen")
        // V1.9.380 -- reuses the existing catalog entry "Chat" (the catalogs follow with the UI, part 1b).
        AuditEntityType.CHAT_GROUP -> gettext("Chat")
        AuditEntityType.DECISION -> gettext("Frist einer Entscheidung")
        AuditEntityType.FISCAL_YEAR_CLOSE -> gettext("Geschäftsjahresabschluss")
        AuditEntityType.JOURNAL_POSTING_REJECTION -> gettext("Buchung wegen Geschäftsjahresabschluss abgelehnt")
        AuditEntityType.CASH_AUDIT_GRANT -> gettext("Kassenprüfungs-Zugang")
        AuditEntityType.CASH_AUDIT_CHAIN_CHECK -> gettext("Prüfung der Protokollkette")
        AuditEntityType.DONATION_RECEIPT -> gettext("Spendenbescheinigung")
        AuditEntityType.COLLECTIVE_RECEIPT_RUN -> gettext("Lauf der Sammelbestätigungen")
        AuditEntityType.COLLECTIVE_RECEIPT -> gettext("Sammelbestätigung")
        AuditEntityType.CERTIFIED_REVERSAL_REJECTION -> gettext("Storno einer bescheinigten Spende abgelehnt")
        AuditEntityType.MEMBER_IMPORT -> gettext("Mitgliederimport")
        AuditEntityType.MEMBER_EXPORT -> gettext("Export der Mitgliederliste")
        AuditEntityType.VOTING_PROXY -> gettext("Stimmrechtsübertragung")
        AuditEntityType.WRITTEN_RESOLUTION -> gettext("Umlaufbeschluss")
    }

fun auditEntityTypeColor(entityType: AuditEntityType): String =
    when (entityType) {
        AuditEntityType.JOURNAL_ENTRY -> "primary"
        AuditEntityType.PARTY_DONATION_VERDICT -> "danger"
        AuditEntityType.RESOLUTION -> "dark"
        AuditEntityType.BOARD_MEMBERSHIP -> "secondary"
        AuditEntityType.CONFERENCE_RECORDING -> "info"
        // "warning" -- distinct from CONFERENCE_RECORDING's "info", matching the Wave 3 design
        // review's D3 "streaming and recording must never be visually confusable" verdict, carried
        // into this audit-log badge too, not just the in-meeting indicator.
        AuditEntityType.CONFERENCE_STREAM -> "warning"
        AuditEntityType.CONFERENCE_STREAM_DESTINATION -> "light"
        // "info" -- matches the Wave 5 design review's D3 in-call "Gastzugang" status badge color
        // ("open guest access is a state of affairs, not an achievement").
        AuditEntityType.CONFERENCE_ROOM -> "info"
        // "danger" -- eine rechtliche Entfernung/Melde-Entscheidung ist die folgenreichste
        // Eintragsart dieses Log, konsistent zu PARTY_DONATION_VERDICT's Einstufung oben.
        AuditEntityType.SOCIAL_POST -> "danger"
        // "warning" -- eine Zahlungs-Konto-Zuordnungsänderung ist administrativ, nicht per se ein
        // Fehlverhalten (anders als PARTY_DONATION_VERDICT/SOCIAL_POST's "danger"), aber finanziell
        // hoch relevant genug, um dieselbe Aufmerksamkeits-Stufe wie CONFERENCE_STREAM zu verdienen.
        AuditEntityType.ORGANIZATION_SETTINGS -> "warning"
        // "primary" -- ein erteiltes/widerrufenes Mandat ist ein finanziell zentraler Vorgang,
        // dieselbe Einstufung wie JOURNAL_ENTRY oben.
        AuditEntityType.SEPA_MANDATE -> "primary"
        // "warning" -- ein Lastschriftlauf-Statuswechsel ist administrativ, dieselbe Einstufung wie
        // ORGANIZATION_SETTINGS oben.
        AuditEntityType.SEPA_DEBIT_BATCH -> "warning"
        // "danger" -- eine ausgestellte Mahnung ist eine folgenreiche, forderungseinzug-nahe
        // Eintragsart, konsistent zu SOCIAL_POST/PARTY_DONATION_VERDICT's Einstufung oben.
        AuditEntityType.DUNNING_NOTICE -> "danger"
        // "secondary" -- a member-record edit is routine administration, the same neutral
        // classification BOARD_MEMBERSHIP already carries above.
        AuditEntityType.MEMBER -> "secondary"
        // "primary" -- a confirmed gateway receipt is a financially central event, same tier as
        // JOURNAL_ENTRY/SEPA_MANDATE above.
        AuditEntityType.PAYMENT_TRANSACTION -> "primary"
        // "dark" -- an API-key lifecycle event (issue/revoke/reissue) is a security-relevant
        // administrative act, the same "not routine, but not a violation either" tier RESOLUTION
        // already carries above.
        AuditEntityType.API_KEY -> "dark"
        // "dark" -- same "security-relevant administrative act" tier as API_KEY above; the two are
        // conceptually linked (an endpoint is 1:1 with an API key).
        AuditEntityType.WEBHOOK_ENDPOINT -> "dark"
        // "primary" -- an automatic bank-statement booking is a financially central event, same
        // tier as JOURNAL_ENTRY/SEPA_MANDATE/PAYMENT_TRANSACTION above.
        AuditEntityType.BANK_STATEMENT_IMPORT -> "primary"
        // "dark" -- a token/connection lifecycle event is a security-relevant administrative act,
        // the same tier API_KEY/WEBHOOK_ENDPOINT already carry above.
        AuditEntityType.ACCOUNTING_EXPORT_CONNECTION -> "dark"
        // "warning" -- a run's start/abort/retry is administrative, not itself a security event
        // (unlike ACCOUNTING_EXPORT_CONNECTION's token handling above); same tier
        // ORGANIZATION_SETTINGS/SEPA_DEBIT_BATCH already carry.
        AuditEntityType.ACCOUNTING_EXPORT_RUN -> "warning"
        // "secondary" -- a ledger-account-to-external-category mapping is routine administration,
        // the same neutral tier MEMBER/BOARD_MEMBERSHIP already carry.
        AuditEntityType.ACCOUNTING_EXPORT_MAPPING -> "secondary"
        // "warning" -- a relief decision (approve/reject/execute) is administrative and financially
        // relevant but not itself a security event, same tier ORGANIZATION_SETTINGS/
        // ACCOUNTING_EXPORT_RUN already carry.
        AuditEntityType.CONTRIBUTION_RELIEF_REQUEST -> "warning"
        // "info" -- ein Reisekosten-Lebenszyklus-Ereignis ist administrativ und finanziell
        // relevant, aber kein Sicherheits- oder Ablehnungs-Ereignis; dieselbe Einstufung wie
        // CONFERENCE_RECORDING/CONFERENCE_ROOM oben.
        AuditEntityType.TRAVEL_EXPENSE_REPORT -> "info"
        // "info" -- gleiche Einstufung wie TRAVEL_EXPENSE_REPORT oben (administrativ, finanziell
        // relevant, kein Sicherheits-/Ablehnungs-Ereignis).
        AuditEntityType.VOLUNTEER_ALLOWANCE_PAYMENT -> "info"
        // "secondary" -- eine Selbstauskunft ist eine reine Rechenschaftspflicht-Tatsache, keine
        // finanzielle Transaktion, gleiche neutrale Einstufung wie MEMBER/ACCOUNTING_EXPORT_MAPPING.
        AuditEntityType.VOLUNTEER_DECLARATION -> "secondary"
        // "warning" -- a bank-account lifecycle event (create/update/delete/set-default) changes
        // where SEPA/invoice letterhead data comes from, same administrative-but-financially-
        // relevant tier ORGANIZATION_SETTINGS/CONTRIBUTION_RELIEF_REQUEST already carry.
        AuditEntityType.BANK_ACCOUNT -> "warning"
        // "primary" -- an open item's own creation/settlement/cancellation is a financially
        // central booking event, same tier as JOURNAL_ENTRY/SEPA_MANDATE/PAYMENT_TRANSACTION above.
        AuditEntityType.OPEN_ITEM -> "primary"
        // "warning" -- a netting is administrative (no money leaves/enters the organization), same
        // tier ORGANIZATION_SETTINGS/SEPA_DEBIT_BATCH already carry.
        AuditEntityType.OPEN_ITEM_NETTING -> "warning"
        // "danger" -- an issued dunning notice is a folgenreiche, forderungseinzug-nahe entry,
        // same tier as the pre-existing DUNNING_NOTICE above.
        AuditEntityType.RECEIVABLE_DUNNING_NOTICE -> "danger"
        // "dark" -- both are access-control administration, same "not routine, but not a
        // violation" tier API_KEY/WEBHOOK_ENDPOINT/ACCOUNTING_EXPORT_CONNECTION already carry.
        AuditEntityType.DOCUMENT -> "dark"
        AuditEntityType.DOCUMENT_FOLDER -> "dark"
        // "secondary" -- routine editorial workflow, not an access-control/compliance action.
        AuditEntityType.ARTICLE -> "secondary"
        // Welle V1.9.13 -- an access-control-relevant grant/chapter-lifecycle action, same tier as MEMBER.
        AuditEntityType.REGIONAL_CHAPTER -> "warning"
        AuditEntityType.REGIONAL_CHAPTER_OFFICER -> "warning"
        // Welle V1.9.18 -- a change to what members are invoiced: folgenreich, same tier as MEMBER/REGIONAL_CHAPTER.
        AuditEntityType.MEMBERSHIP_TIER -> "warning"
        // Welle V1.9.30 -- a non-binding opinion poll: informational, no money or access rights involved.
        AuditEntityType.POLL -> "info"
        AuditEntityType.ENCOUNTER_SPACE -> "info"
        // Welle V1.9.82 -- an import of past events: informational, no money or access rights involved.
        AuditEntityType.EVENT -> "info"
        AuditEntityType.EVENT_IMPORT -> "info"
        // Welle V1.9.102 -- an automatic end of a committee seat: informational (the status change itself is audited separately).
        AuditEntityType.COMMITTEE_MEMBERSHIP -> "info"
        AuditEntityType.ARTICLE_IMPORT -> "info"
        AuditEntityType.ARTICLE_BULK_APPROVED -> "info"
        AuditEntityType.ARTICLE_IMPORT_IMAGES_APPLIED -> "info"
        AuditEntityType.MAILING_LIST -> "info"
        AuditEntityType.MAILING_MESSAGE -> "info"
        AuditEntityType.COMMITTEE -> "info"
        // "warning" -- a payment file leaves the system; same administrative-but-financial class as BANK_ACCOUNT.
        AuditEntityType.TRAVEL_EXPENSE_SEPA_BATCH -> "warning"
        // Welle V1.9.125 -- a person-to-person arrangement, no money moves: the neutral hue.
        AuditEntityType.CARPOOL_PARTICIPATION -> "secondary"
        // Welle V1.9.129 -- configuration of a cosmetic feature: the neutral hue.
        AuditEntityType.VIDEO_OVERLAY -> "secondary"
        AuditEntityType.AGREEMENT_TEXT -> "secondary"
        // "warning" -- a recording of a person is a consequential act (like CONFERENCE_STREAM), never colour alone: the label says it too.
        AuditEntityType.PULPIT_RECORDING -> "warning"
        // Same reasoning as PULPIT_RECORDING: a release that allows recording persons is a consequential act; the label says it too.
        AuditEntityType.EVENT_CAPTURE -> "warning"
        AuditEntityType.TRAVEL_EXPENSE_DOCUMENT -> "secondary"
        AuditEntityType.TENDER -> "secondary"
        AuditEntityType.EVENT_REGISTRATION_EXPORT -> "warning"
        AuditEntityType.ATTACHED_IMAGE -> "secondary"
        AuditEntityType.PARTG_REPORT_SHEET -> "primary"
        AuditEntityType.PARTG_REPORT_POSITION -> "secondary"
        AuditEntityType.LUPABB_SYNC_RUN -> "primary"
        AuditEntityType.LUPABB_SYNC_CONFIG -> "secondary"
        AuditEntityType.MEETING_EVENT_LINK -> "secondary"
        AuditEntityType.MEETING_SESSION -> "secondary"
        AuditEntityType.DIRECT_MESSAGE_GROUP_SEND -> "secondary"
        AuditEntityType.PARTNER_SERVER -> "secondary"
        AuditEntityType.FEDERATION_RELATIONSHIP,
        AuditEntityType.TRUST_ANCHOR_SIGNING_KEY,
        AuditEntityType.TRUST_ANCHOR_POOL_MEMBER,
        AuditEntityType.TRUSTED_EXTERNAL_ANCHOR,
        -> "secondary"
        AuditEntityType.PARTNER_BLOCKLIST -> "secondary"
        AuditEntityType.ACTIVISM_ACTION -> "secondary"
        AuditEntityType.ACTIVISM_CONTRIBUTION -> "secondary"
        AuditEntityType.ACTIVISM_REPORT -> "secondary"
        AuditEntityType.ACTIVISM_SETTINGS -> "secondary"
        AuditEntityType.PARTG_REPORT_EXPORT -> "secondary"
        AuditEntityType.PARTG_REPORT_ANNEX -> "secondary"
        AuditEntityType.PARTG_REPORT_NOTES -> "secondary"
        AuditEntityType.PARTG_ACCOUNT_MAPPING -> "secondary"
        AuditEntityType.PARTG_UNIT_MODE -> "secondary"
        AuditEntityType.REGIONAL_CHAPTER_TREASURER -> "secondary"
        AuditEntityType.PARTG_INTRA_TRANSFER -> "secondary"
        AuditEntityType.PARTG_DONOR_COMBINATION -> "secondary"
        AuditEntityType.PARTG_REPORT_VERSION -> "secondary"
        AuditEntityType.PARTG_REPORT_DECLARATION -> "secondary"
        AuditEntityType.PARTG_REPORT_DEADLINE -> "secondary"
        AuditEntityType.PARTG_LARGE_DONOR_PROPOSAL -> "secondary"
        // V1.9.297 -- a notice board entry is an administrative act without money of its own (the LTR booking has its own ledger entry): neutral hue.
        AuditEntityType.BULLETIN_NOTICE -> "secondary"
        // V1.9.304 -- a room poll is a non-binding mood picture: neutral hue.
        AuditEntityType.CONFERENCE_ROOM_POLL -> "secondary"
        // V1.9.310 (R6b) -- access control for a reader, no money: neutral hue.
        AuditEntityType.PARTG_REVIEWER_ACCESS -> "secondary"
        // V1.9.311 -- a consent record, no money: neutral hue.
        AuditEntityType.CARPOOL_FEDERATION_OPT_IN -> "secondary"
        // V1.9.312 -- a transfer record, no money: neutral hue.
        AuditEntityType.CARPOOL_FEDERATION_FEED -> "secondary"
        // "warning" -- an issuance of LTR is a consequential act; the label says it too, never colour alone.
        AuditEntityType.MEETING_REWARD_POLICY -> "warning"
        AuditEntityType.MEETING_REWARD_SETTLEMENT -> "warning"
        // V1.9.320 -- no LTR and no money moves through Lapis for a Fiat auction: neutral hue.
        AuditEntityType.AUCTION -> "secondary"
        AuditEntityType.AUCTION_FEDERATION_FEED -> "secondary"
        AuditEntityType.PRICE_ORACLE_REFERENCE_RATE -> "warning"
        AuditEntityType.PRICE_ORACLE_CONVERSION -> "warning"
        AuditEntityType.TRAVEL_EXPENSE_LTR_PAYOUT -> "warning"
        AuditEntityType.DONATION -> "warning"
        AuditEntityType.CARPOOL_TRANSLATION_CONSENT -> "secondary"
        AuditEntityType.MEETING -> "secondary"
        AuditEntityType.MEETING_SERIES -> "secondary"
        AuditEntityType.MEETING_INVITATION -> "secondary"
        AuditEntityType.MEETING_MINORITY_REQUEST -> "secondary"
        AuditEntityType.MEMBER_INVITATION_CONSENT -> "secondary"
        AuditEntityType.CHAT_GROUP -> "secondary"
        AuditEntityType.DECISION -> "secondary"
        AuditEntityType.FISCAL_YEAR_CLOSE -> "primary"
        AuditEntityType.JOURNAL_POSTING_REJECTION -> "warning"
        AuditEntityType.CASH_AUDIT_GRANT -> "primary"
        AuditEntityType.CASH_AUDIT_CHAIN_CHECK -> "info"
        AuditEntityType.DONATION_RECEIPT -> "success"
        AuditEntityType.COLLECTIVE_RECEIPT_RUN -> "primary"
        AuditEntityType.COLLECTIVE_RECEIPT -> "success"
        AuditEntityType.CERTIFIED_REVERSAL_REJECTION -> "warning"
        AuditEntityType.MEMBER_IMPORT -> "primary"
        AuditEntityType.MEMBER_EXPORT -> "warning"
        AuditEntityType.VOTING_PROXY -> "primary"
        AuditEntityType.WRITTEN_RESOLUTION -> "primary"
    }

// ------------------------------------------------------------------------------------------------
// Screen 2 of 5 -- BackupScreen.kt. Not part of the original D12 table (that table only lists the
// twelve enums shared by *later* screens' DTOs) -- `BackupOperationType`/`BackupOperationStatus`
// are added here now, following the same file/shape convention, because `BackupScreen.kt`'s
// operations log needs exactly the same `statusBadge`-driven grammar every other screen's log/list
// view already uses.
// ------------------------------------------------------------------------------------------------

/** `typeBadge` grammar (outline) -- EXPORT/RESTORE is a fixed classification of which kind of
 * operation a `backup_operation_log` row records, not a lifecycle status. */
fun backupOperationTypeLabel(type: BackupOperationType): String =
    when (type) {
        BackupOperationType.EXPORT -> gettext("Export")
        BackupOperationType.RESTORE -> gettext("Wiederherstellung")
    }

fun backupOperationTypeColor(type: BackupOperationType): String =
    when (type) {
        BackupOperationType.EXPORT -> "primary"
        BackupOperationType.RESTORE -> "warning"
    }

/** `statusBadge` grammar (filled) -- the outcome of one already-finished attempt, per the Backup
 * screen design decision ("Operations log ... reuse `statusBadge` for SUCCEEDED=success/
 * FAILED=danger"). */
fun backupOperationStatusLabel(status: BackupOperationStatus): String =
    when (status) {
        BackupOperationStatus.SUCCEEDED -> gettext("Erfolgreich")
        BackupOperationStatus.FAILED -> gettext("Fehlgeschlagen")
    }

fun backupOperationStatusColor(status: BackupOperationStatus): String =
    when (status) {
        BackupOperationStatus.SUCCEEDED -> "success"
        BackupOperationStatus.FAILED -> "danger"
    }

// ------------------------------------------------------------------------------------------------
// Screen 3 of 5 -- DsgvoComplianceScreen.kt (AVV-Register/TOMs/DSFA/Datenpannenmeldung). Design
// decision D12's consolidated table is the binding source for every color below.
// ------------------------------------------------------------------------------------------------

/** `statusBadge` grammar (filled) -- an AVV-register row's lifecycle status. Always rendered
 * paired with [activeStatusBadge] (D11), never alone -- see `DsgvoComplianceScreen.kt`. */
fun avvStatusLabel(status: AvvStatus): String =
    when (status) {
        AvvStatus.NONE -> gettext("Kein AVV")
        AvvStatus.DRAFT -> gettext("Entwurf")
        AvvStatus.SIGNED -> gettext("Unterzeichnet")
    }

fun avvStatusColor(status: AvvStatus): String =
    when (status) {
        AvvStatus.NONE -> "secondary"
        AvvStatus.DRAFT -> "warning"
        AvvStatus.SIGNED -> "success"
    }

/** `typeBadge` grammar (outline) -- the eight standard TOM categories, a fixed classification, not
 * a lifecycle status. German names per Anlage zu §64 BDSG / Orientierungshilfe der
 * Aufsichtsbehörden -- see [TomCategory] KDoc for the "verify against current text" caveat this
 * label set inherits unchanged. `PHYSICAL_ACCESS_CONTROL`/`SEPARATION_CONTROL` deliberately share
 * `dark` (D12: "both perimeter-flavored, least likely pair needing snap disambiguation"). */
fun tomCategoryLabel(category: TomCategory): String =
    when (category) {
        TomCategory.PHYSICAL_ACCESS_CONTROL -> gettext("Zutrittskontrolle")
        TomCategory.SYSTEM_ACCESS_CONTROL -> gettext("Zugangskontrolle")
        TomCategory.DATA_ACCESS_CONTROL -> gettext("Zugriffskontrolle")
        TomCategory.TRANSFER_CONTROL -> gettext("Weitergabekontrolle")
        TomCategory.INPUT_CONTROL -> gettext("Eingabekontrolle")
        TomCategory.ORDER_CONTROL -> gettext("Auftragskontrolle")
        TomCategory.AVAILABILITY_CONTROL -> gettext("Verfügbarkeitskontrolle")
        TomCategory.SEPARATION_CONTROL -> gettext("Trennungsgebot")
    }

fun tomCategoryColor(category: TomCategory): String =
    when (category) {
        TomCategory.PHYSICAL_ACCESS_CONTROL -> "dark"
        TomCategory.SYSTEM_ACCESS_CONTROL -> "primary"
        TomCategory.DATA_ACCESS_CONTROL -> "info"
        TomCategory.TRANSFER_CONTROL -> "secondary"
        TomCategory.INPUT_CONTROL -> "warning"
        TomCategory.ORDER_CONTROL -> "success"
        TomCategory.AVAILABILITY_CONTROL -> "danger"
        TomCategory.SEPARATION_CONTROL -> "dark"
    }

/** `statusBadge` grammar (filled) -- a DSFA/DPIA row's lifecycle status. */
fun dsfaStatusLabel(status: DsfaStatus): String =
    when (status) {
        DsfaStatus.DRAFT -> gettext("Entwurf")
        DsfaStatus.COMPLETED -> gettext("Abgeschlossen")
        DsfaStatus.OUTDATED_REVIEW_DUE -> gettext("Überholt -- Überprüfung fällig")
    }

fun dsfaStatusColor(status: DsfaStatus): String =
    when (status) {
        DsfaStatus.DRAFT -> "secondary"
        DsfaStatus.COMPLETED -> "success"
        DsfaStatus.OUTDATED_REVIEW_DUE -> "warning"
    }

/** `statusBadge` grammar (filled) -- a data-breach incident's lifecycle status. `REPORTED` gets
 * `danger` deliberately (D12: "freshly reported = urgent by default"); `CLOSED` gets `dark`, not
 * `success` (D12: "closing a breach file is not a win"). */
fun breachStatusLabel(status: BreachStatus): String =
    when (status) {
        BreachStatus.REPORTED -> gettext("Gemeldet")
        BreachStatus.UNDER_ASSESSMENT -> gettext("In Prüfung")
        BreachStatus.NOTIFIED_AUTHORITY -> gettext("Aufsichtsbehörde benachrichtigt")
        BreachStatus.NO_NOTIFICATION_REQUIRED -> gettext("Keine Meldung erforderlich")
        BreachStatus.CLOSED -> gettext("Abgeschlossen")
    }

fun breachStatusColor(status: BreachStatus): String =
    when (status) {
        BreachStatus.REPORTED -> "danger"
        BreachStatus.UNDER_ASSESSMENT -> "warning"
        BreachStatus.NOTIFIED_AUTHORITY -> "info"
        BreachStatus.NO_NOTIFICATION_REQUIRED -> "secondary"
        BreachStatus.CLOSED -> "dark"
    }

/** `statusBadge` grammar (filled) -- D7's exact color escalation for the Art. 33(1) 72h clock.
 * `SATISFIED` deliberately gets `secondary`, NOT `success` -- [BreachDeadlineStatus] KDoc:
 * "notification recorded", regardless of whether it landed before or after the deadline; coloring
 * it green would falsely claim "you made it in time". */
fun breachDeadlineStatusLabel(status: BreachDeadlineStatus): String =
    when (status) {
        BreachDeadlineStatus.WITHIN_WINDOW -> gettext("Frist läuft")
        BreachDeadlineStatus.DUE_SOON -> gettext("Frist bald fällig")
        BreachDeadlineStatus.OVERDUE -> gettext("Frist überschritten")
        BreachDeadlineStatus.SATISFIED -> gettext("Meldung erfolgt")
    }

fun breachDeadlineStatusColor(status: BreachDeadlineStatus): String =
    when (status) {
        BreachDeadlineStatus.WITHIN_WINDOW -> "success"
        BreachDeadlineStatus.DUE_SOON -> "warning"
        BreachDeadlineStatus.OVERDUE -> "danger"
        BreachDeadlineStatus.SATISFIED -> "secondary"
    }

/** `statusBadge` grammar (filled) -- [DpiaRiskBand] is a read-time-only display band ([DpiaRiskBand]
 * KDoc: "Not an Art. 35 DSGVO necessity determination"), but still a value the user watches change
 * as `riskLikelihood`/`riskSeverity` inputs change, hence `statusBadge` not `typeBadge`. `CRITICAL`
 * gets `dark` (D12: "heat-scale convention: dark reads as beyond red"). */
fun dpiaRiskBandLabel(band: DpiaRiskBand): String =
    when (band) {
        DpiaRiskBand.LOW -> gettext("Niedrig")
        DpiaRiskBand.MEDIUM -> gettext("Mittel")
        DpiaRiskBand.HIGH -> gettext("Hoch")
        DpiaRiskBand.CRITICAL -> gettext("Kritisch")
    }

fun dpiaRiskBandColor(band: DpiaRiskBand): String =
    when (band) {
        DpiaRiskBand.LOW -> "success"
        DpiaRiskBand.MEDIUM -> "warning"
        DpiaRiskBand.HIGH -> "danger"
        DpiaRiskBand.CRITICAL -> "dark"
    }

/** `statusBadge` grammar (filled) -- the raw human-entered likelihood/severity inputs that feed
 * [DpiaRiskBand] (DSFA tab) and the human-entered breach severity (Breach tab), same 3-step subset
 * of [dpiaRiskBandColor]'s scale for visual consistency between the two risk inputs and their
 * derived band (D12). */
fun riskLevelLabel(level: RiskLevel): String =
    when (level) {
        RiskLevel.LOW -> gettext("Niedrig")
        RiskLevel.MEDIUM -> gettext("Mittel")
        RiskLevel.HIGH -> gettext("Hoch")
    }

fun riskLevelColor(level: RiskLevel): String =
    when (level) {
        RiskLevel.LOW -> "success"
        RiskLevel.MEDIUM -> "warning"
        RiskLevel.HIGH -> "danger"
    }

// ------------------------------------------------------------------------------------------------
// Screen 4 of 5 -- DsgvoRightsScreen.kt (member-facing export/erasure rights + ADMIN decide/execute
// workflow). Design decision D12's consolidated table is the binding source for every color below.
// ------------------------------------------------------------------------------------------------

/** `statusBadge` grammar (filled) -- an erasure request's lifecycle status, the thing both the
 * requesting member and the deciding ADMIN watch progress through REQUESTED -> APPROVED/REJECTED ->
 * COMPLETED. D12: `APPROVED` deliberately gets `warning` ("alarming -- one click from irreversible"),
 * `REJECTED` gets `dark` ("neutral terminal, no harm done"), `COMPLETED` gets `danger`, never
 * `success` -- data loss is not a "success" color even though the workflow completed as designed. */
fun erasureStatusLabel(status: ErasureStatus): String =
    when (status) {
        ErasureStatus.REQUESTED -> gettext("Beantragt")
        ErasureStatus.APPROVED -> gettext("Genehmigt")
        ErasureStatus.REJECTED -> gettext("Abgelehnt")
        ErasureStatus.COMPLETED -> gettext("Ausgeführt")
    }

fun erasureStatusColor(status: ErasureStatus): String =
    when (status) {
        ErasureStatus.REQUESTED -> "secondary"
        ErasureStatus.APPROVED -> "warning"
        ErasureStatus.REJECTED -> "dark"
        ErasureStatus.COMPLETED -> "danger"
    }

/** `typeBadge` grammar (outline) -- which of the two erasure modes a request carries, a fixed
 * classification chosen once at request time, not a value that itself progresses. */
fun erasureModeLabel(mode: ErasureMode): String =
    when (mode) {
        ErasureMode.ANONYMIZE -> gettext("Anonymisierung")
        ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED -> gettext("Anonymisierung + Hartlöschung eigener Nachrichten")
    }

fun erasureModeColor(mode: ErasureMode): String =
    when (mode) {
        ErasureMode.ANONYMIZE -> "info"
        ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED -> "danger"
    }

/** D5: the plain-language consequence line for each [ErasureMode] -- shown to the requesting member
 * at request time, repeated read-only to the deciding ADMIN, and shown a third and final time in
 * `executeErasureConfirmDialog` at the point of irrevocable commitment (D4/D5's "never just the raw
 * enum name" rule). */
fun erasureModeDescription(mode: ErasureMode): String =
    when (mode) {
        ErasureMode.ANONYMIZE ->
            gettext(
                "Ihr Mitgliedsdatensatz bleibt als anonymer Platzhalter bestehen (z. B. damit Beitragshistorie " +
                    "und Buchungen konsistent bleiben). Persönliche Felder werden geleert oder anonymisiert.",
            )
        ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED ->
            gettext(
                "Zusätzlich zur Anonymisierung werden von Ihnen selbst versendete Nachrichten hart gelöscht, " +
                    "soweit dem keine gesetzliche Aufbewahrungspflicht entgegensteht. Von Ihnen empfangene " +
                    "Nachrichten anderer Mitglieder bleiben unberührt.",
            )
    }

/** `statusBadge` grammar (filled) -- which kind of DSGVO-rights event a
 * `DsgvoAuditLogEntryDto` row records. Colors deliberately mirror [erasureStatusColor]'s own scale
 * (`ERASURE_REQUESTED`=secondary, `ERASURE_APPROVED`=warning, `ERASURE_REJECTED`=dark,
 * `ERASURE_EXECUTED`=danger) so the audit trail and the live request status read as the same visual
 * language for the same underlying transition; `EXPORT` is unrelated to the erasure state machine
 * and gets its own `info` hue. */
fun dsgvoAuditActionLabel(action: DsgvoAuditAction): String =
    when (action) {
        DsgvoAuditAction.EXPORT -> gettext("Auskunft exportiert")
        DsgvoAuditAction.ERASURE_REQUESTED -> gettext("Löschung beantragt")
        DsgvoAuditAction.ERASURE_APPROVED -> gettext("Löschung genehmigt")
        DsgvoAuditAction.ERASURE_REJECTED -> gettext("Löschung abgelehnt")
        DsgvoAuditAction.ERASURE_EXECUTED -> gettext("Löschung ausgeführt")
    }

fun dsgvoAuditActionColor(action: DsgvoAuditAction): String =
    when (action) {
        DsgvoAuditAction.EXPORT -> "info"
        DsgvoAuditAction.ERASURE_REQUESTED -> "secondary"
        DsgvoAuditAction.ERASURE_APPROVED -> "warning"
        DsgvoAuditAction.ERASURE_REJECTED -> "dark"
        DsgvoAuditAction.ERASURE_EXECUTED -> "danger"
    }

// ------------------------------------------------------------------------------------------------
// Screen 5 of 5 -- BoardMembershipScreen.kt (Vorstandsregister + Transparenzregister-Bericht +
// Erinnerungen). This is D12's originally-listed twelfth and final enum -- see this file's header
// comment ("this file's remaining enum from D12's table (BoardChangeType) belongs to screen 5").
// ------------------------------------------------------------------------------------------------

/** `statusBadge` grammar (filled) -- which half of a Vorstandsaenderung a
 * [network.lapis.cloud.shared.domain.TransparenzregisterReminderDto] row records, the thing a
 * BOARD/ADMIN reviewer watches accumulate over time. D12: `LEFT` deliberately gets `secondary`, not
 * a negative-flavored hue -- "leaving isn't inherently negative -- term expiry is routine". */
fun boardChangeTypeLabel(type: BoardChangeType): String =
    when (type) {
        BoardChangeType.JOINED -> gettext("Eingetreten")
        BoardChangeType.LEFT -> gettext("Ausgeschieden")
    }

fun boardChangeTypeColor(type: BoardChangeType): String =
    when (type) {
        BoardChangeType.JOINED -> "success"
        BoardChangeType.LEFT -> "secondary"
    }
