package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import network.lapis.cloud.server.branding.BrandConfig
import network.lapis.cloud.server.branding.ResolvedBranding
import network.lapis.cloud.server.dsgvo.PersonalDataRegistry
import network.lapis.cloud.server.legal.LegalConfig

private fun envOf(vararg pairs: Pair<String, String>): (String) -> String? {
    val map = pairs.toMap()
    return { key -> map[key] }
}

private fun completeLegalConfig(vararg overrides: Pair<String, String>): LegalConfig {
    val defaults =
        mapOf(
            LegalConfig.ENV_OPERATOR_NAME to "Beispielverein e. V.",
            LegalConfig.ENV_STREET to "Musterweg 1",
            LegalConfig.ENV_POSTAL_CODE to "12345",
            LegalConfig.ENV_CITY to "Musterstadt",
            LegalConfig.ENV_COUNTRY to "Deutschland",
            LegalConfig.ENV_CONTACT_EMAIL to "info@example.org",
            LegalConfig.ENV_REPRESENTATIVE to "Max Muster",
        )
    return LegalConfig.load(envOf(*(defaults + overrides.toMap()).toList().toTypedArray()))
}

/** Pure renderer tests -- NO `testApplication`, NO DB, mirrors `SocialPublicHtmlTest`'s own structure. */
class LegalHtmlTest :
    FunSpec({
        val baseUrl = "https://cloud.lapisproject.dev"
        val branding = ResolvedBranding(title = BrandConfig.DEFAULT_TITLE, logoAvailable = false, logoPath = null)

        fun imprint(
            legal: LegalConfig,
            lang: PublicLanguage = PublicLanguage.DE,
        ): String =
            LegalHtml.imprintPage(legal = legal, baseUrl = baseUrl, branding = branding, lang = lang, nav = PublicNavAvailability.NONE)

        fun privacy(
            legal: LegalConfig,
            lang: PublicLanguage = PublicLanguage.DE,
        ): String =
            LegalHtml.privacyPage(legal = legal, baseUrl = baseUrl, branding = branding, lang = lang, nav = PublicNavAvailability.NONE)

        test("V1.6.1: the KI-assistance privacy paragraph appears only when the AI layer is operational") {
            val legal = completeLegalConfig()
            LegalHtml
                .privacyPage(
                    legal = legal,
                    baseUrl = baseUrl,
                    branding = branding,
                    lang = PublicLanguage.DE,
                    nav = PublicNavAvailability.NONE,
                ).let {
                    it shouldNotContain "KI-gestützte Satzungsauskunft"
                }
            val enabled =
                LegalHtml.privacyPage(
                    legal = legal,
                    baseUrl = baseUrl,
                    branding = branding,
                    lang = PublicLanguage.DE,
                    nav = PublicNavAvailability.NONE,
                    aiAssistantEnabled = true,
                )
            enabled shouldContain "KI-gestützte Satzungsauskunft"
            enabled shouldContain "Art. 28 DSGVO"
            enabled shouldContain "Art. 6 Abs. 1 lit. a DSGVO"
        }

        test("V1.8.1: the MCP-access privacy paragraph appears only when the MCP layer is operational") {
            val legal = completeLegalConfig()
            LegalHtml
                .privacyPage(
                    legal = legal,
                    baseUrl = baseUrl,
                    branding = branding,
                    lang = PublicLanguage.DE,
                    nav = PublicNavAvailability.NONE,
                ).let {
                    it shouldNotContain "MCP-Zugang für KI-Agenten"
                }
            val enabled =
                LegalHtml.privacyPage(
                    legal = legal,
                    baseUrl = baseUrl,
                    branding = branding,
                    lang = PublicLanguage.DE,
                    nav = PublicNavAvailability.NONE,
                    mcpEnabled = true,
                )
            enabled shouldContain "MCP-Zugang für KI-Agenten"
            enabled shouldContain "Art. 6 Abs. 1 lit. a DSGVO"
        }

        test("H1: complete config -- imprint shows fields, no incomplete notice") {
            val html = imprint(legal = completeLegalConfig())
            html shouldContain "Beispielverein e. V."
            html shouldContain "Musterweg 1"
            html shouldContain "12345"
            html shouldContain "Musterstadt"
            html shouldContain "Deutschland"
            html shouldContain "Max Muster"
            html shouldContain "info@example.org"
            html shouldNotContain "legal-incomplete"
        }

        test("H1b: complete config -- privacy page shows the same responsible-party fields") {
            val html = privacy(legal = completeLegalConfig())
            html shouldContain "Beispielverein e. V."
            html shouldContain "Musterweg 1"
            html shouldNotContain "legal-incomplete"
        }

        test("H2: empty config -- incomplete notice shown, no placeholder, missing var names listed") {
            val empty = LegalConfig.load(envOf())
            val html = imprint(legal = empty)
            html shouldContain "legal-incomplete"
            html shouldContain LegalConfig.ENV_OPERATOR_NAME
            html shouldContain LegalConfig.ENV_STREET
            html shouldNotContain "["
        }

        test("H3: partial config (only operatorName) -- incomplete notice still shown") {
            val partial = LegalConfig.load(envOf(LegalConfig.ENV_OPERATOR_NAME to "Beispielverein e. V."))
            val html = imprint(legal = partial)
            html shouldContain "legal-incomplete"
        }

        test("H4: XSS -- every one of the 14 config fields is escaped, never raw, on whichever page(s) render it") {
            val payload = "<script>alert(1)</script>"
            // field -> at least one page that is expected to render it (see LegalHtml.renderImprintBody/
            // renderPrivacyBody -- registerCourt/registerNumber/vatId/mstvResponsible are IMPRINT-only,
            // dpoContact/supervisoryAuthority are PRIVACY-only, the rest appear on both).
            val fieldToRenderingPage =
                mapOf(
                    LegalConfig.ENV_OPERATOR_NAME to true,
                    LegalConfig.ENV_STREET to true,
                    LegalConfig.ENV_POSTAL_CODE to true,
                    LegalConfig.ENV_CITY to true,
                    LegalConfig.ENV_COUNTRY to true,
                    LegalConfig.ENV_REPRESENTATIVE to true,
                    LegalConfig.ENV_PHONE to true,
                    LegalConfig.ENV_REGISTER_COURT to true,
                    LegalConfig.ENV_REGISTER_NUMBER to true,
                    LegalConfig.ENV_VAT_ID to true,
                    LegalConfig.ENV_MSTV_RESPONSIBLE to true,
                    LegalConfig.ENV_DPO_CONTACT to false,
                    LegalConfig.ENV_SUPERVISORY_AUTHORITY to false,
                )
            fieldToRenderingPage.forEach { (name, onImprint) ->
                val legal = completeLegalConfig(name to payload)
                val imprintHtml = imprint(legal = legal)
                val privacyHtml = privacy(legal = legal)
                imprintHtml shouldNotContain "<script>alert"
                privacyHtml shouldNotContain "<script>alert"
                val pageWithField = if (onImprint) imprintHtml else privacyHtml
                pageWithField shouldContain "&lt;script&gt;"
            }
            // contactEmail is form-validated (LegalConfig), so a script payload there is rejected
            // to null upstream -- H9 covers contactEmail's own href-construction escaping.
        }

        test("H4b: XSS in operatorName -- attribute-breaking payload is escaped in city too") {
            val legal = completeLegalConfig(LegalConfig.ENV_CITY to "\"><img src=x onerror=alert(1)>")
            val html = imprint(legal = legal)
            html shouldNotContain "<img src=x onerror=alert(1)>"
            html shouldContain "&lt;img"
        }

        test("H5: determinism -- two renders of identical input are byte-identical") {
            val legal = completeLegalConfig()
            imprint(legal = legal, lang = PublicLanguage.EN) shouldBe imprint(legal = legal, lang = PublicLanguage.EN)
            privacy(legal = legal) shouldBe privacy(legal = legal)
        }

        test("H6: robots is noindex,follow; no <script; no hreflang alternates in <head>") {
            val html = imprint(legal = completeLegalConfig())
            html shouldContain "noindex,follow"
            html shouldNotContain "<script"
            val headSection = html.substringBefore("</head>")
            headSection shouldNotContain "rel=\"alternate\""
        }

        test("H7: full-text container carries lang=\"de\", <html> carries the chrome language") {
            val html = imprint(legal = completeLegalConfig(), lang = PublicLanguage.FR)
            html shouldContain "<html lang=\"fr\">"
            html shouldContain "<div lang=\"de\">"
        }

        test("H8: for every supported language, the chrome translates but the heading stays German") {
            PublicLanguage.entries.forEach { lang ->
                imprint(legal = completeLegalConfig(), lang = lang) shouldContain "Impressum"
                privacy(legal = completeLegalConfig(), lang = lang) shouldContain "Datenschutzerklärung"
            }
        }

        test("H9: contactEmail produces mailto: only when set; null produces neither href nor mailto:null") {
            val withEmail = imprint(legal = completeLegalConfig(LegalConfig.ENV_CONTACT_EMAIL to "info@example.org"))
            withEmail shouldContain "href=\"mailto:info@example.org\""

            val withoutEmail =
                LegalConfig.load(
                    envOf(
                        LegalConfig.ENV_OPERATOR_NAME to "Beispielverein e. V.",
                        LegalConfig.ENV_STREET to "Musterweg 1",
                        LegalConfig.ENV_POSTAL_CODE to "12345",
                        LegalConfig.ENV_CITY to "Musterstadt",
                        LegalConfig.ENV_COUNTRY to "Deutschland",
                        LegalConfig.ENV_REPRESENTATIVE to "Max Muster",
                    ),
                )
            val htmlWithoutEmail = imprint(legal = withoutEmail)
            htmlWithoutEmail shouldNotContain "href=\"mailto:"
            htmlWithoutEmail shouldNotContain "mailto:null"
        }

        test("H10: optional sections are fully absent when unset -- no empty headings") {
            val html = imprint(legal = completeLegalConfig())
            html shouldNotContain "Registereintrag"
            html shouldNotContain "Umsatzsteuer-Identifikationsnummer"
            html shouldNotContain "§ 18 Abs. 2 MStV"

            val withOptional =
                completeLegalConfig(
                    LegalConfig.ENV_REGISTER_COURT to "Amtsgericht Musterstadt",
                    LegalConfig.ENV_REGISTER_NUMBER to "VR 1234",
                    LegalConfig.ENV_VAT_ID to "DE123456789",
                    LegalConfig.ENV_MSTV_RESPONSIBLE to "Max Muster",
                )
            val htmlWithOptional = imprint(legal = withOptional)
            htmlWithOptional shouldContain "Registereintrag"
            htmlWithOptional shouldContain "Amtsgericht Musterstadt"
            htmlWithOptional shouldContain "Umsatzsteuer-Identifikationsnummer"
            htmlWithOptional shouldContain "§ 18 Abs. 2 MStV"
        }

        test("both pages render the template/no-legal-advice disclaimer") {
            val legal = completeLegalConfig()
            imprint(legal = legal) shouldContain "stellt keine Rechtsberatung dar"
            privacy(legal = legal) shouldContain "stellt keine Rechtsberatung dar"
        }

        test("no DB/Reader import used by this renderer -- neither page mentions member counts or statistics") {
            val html = privacy(legal = completeLegalConfig())
            html shouldNotContain "Mitglieder</div"
        }

        test(
            "H11: multi-line representative/dpoContact keep their line breaks -- regression guard, " +
                "LegalConfig allows '\\n' in these two fields specifically so operators can list " +
                "multiple named persons, and plain HTML <p> collapses '\\n' to a single space " +
                "without the 'legal-multiline' (white-space: pre-wrap) class",
        ) {
            val legal =
                completeLegalConfig(
                    LegalConfig.ENV_REPRESENTATIVE to "Max Muster\nErika Muster",
                    LegalConfig.ENV_DPO_CONTACT to "Datenschutz-Team\nDSB Meier",
                )
            val imprintHtml = imprint(legal = legal)
            imprintHtml shouldContain "class=\"legal-multiline\">Max Muster\nErika Muster</"

            val privacyHtml = privacy(legal = legal)
            privacyHtml shouldContain "class=\"legal-multiline\">Max Muster\nErika Muster</"
            privacyHtml shouldContain "class=\"legal-multiline\">Datenschutz-Team\nDSB Meier</"
        }

        test(
            "H12: PersonalDataCoverageGuard -- every PersonalDataRegistry contributor is either " +
                "textually described in the privacy page's purpose list, or carries a written " +
                "allowlist reason here for why it is deliberately covered only by an umbrella " +
                "bullet. Guards against exactly the kind of gap found by review in LegalHtml.kt's " +
                "'Zwecke und Rechtsgrundlagen'-Liste (PoliticianPersonalData/" +
                "BackupOperationPersonalData/DsgvoCompliancePersonalData had a live contributor " +
                "each but no matching sentence on the page) -- 'clean check' alone did not catch " +
                "that gap because a missing bullet does not fail PersonalDataCoverageTest's " +
                "information_schema walk, only THIS test walks the rendered legal text itself.",
        ) {
            // aiAssistantEnabled = true / keycloakEnabled = true: both paragraphs are conditional
            // (V1.6.1 / V1.7.1), so the guard must render the variant in which every optional
            // contributor actually has processing to describe.
            val html =
                LegalHtml.privacyPage(
                    legal = completeLegalConfig(),
                    baseUrl = baseUrl,
                    branding = branding,
                    lang = PublicLanguage.DE,
                    nav = PublicNavAvailability.NONE,
                    aiAssistantEnabled = true,
                    keycloakEnabled = true,
                    mcpEnabled = true,
                    memberFinderEnabled = true,
                )
            val purposesSection =
                html.substringAfter("Zwecke und Rechtsgrundlagen der Verarbeitung").substringBefore("Empfänger")
            // V1.9.300 -- the old spelling is gone from the rendered privacy page.
            html shouldNotContain "Mitfahrerzentrale"

            // sectionKey -> a substring that must appear in the purposes list for that
            // contributor's domain to count as "described". Keep these keywords narrow enough
            // that a future rename/removal of the matching prose actually breaks this test.
            val keywordBySectionKey =
                mapOf(
                    "foundation" to "Stammdaten",
                    "registration" to "Registrierungs-Workflow",
                    "contributions" to "Beiträge,",
                    "dunning" to "Mahnwesen",
                    "documents" to "Dokumentenablage",
                    "communication" to "interne Kommunikation",
                    "carpool" to "Mitfahrzentrale",
                    // V1.9.297 -- the bulletin board: notices, LTR spent on them, the board's removal reason and note.
                    "bulletinBoard" to "Schwarzes Brett (Aushänge der Mitglieder)",
                    "polls" to "Umfragen",
                    // V1.9.304 -- room polls: the "who has answered" marker of a running poll, deleted when it ends.
                    "roomPolls" to "Umfragen in Videokonferenzen",
                    // V1.9.246 -- the actions: responsible persons, reported quantities and the bare "I come" signals.
                    "activism" to "Aktionen (Planung von Vorhaben der Organisation)",
                    // V1.9.147 -- the conditional finder paragraph exists now (rendered with memberFinderEnabled = true above).
                    "memberFinder" to "Mitglieder-Finder",
                    "governance" to "Gremien",
                    "elections" to "Wahlen",
                    "systemic_consensus" to "Abstimmungsverfahren",
                    "accounting" to "Buchhaltung",
                    "postalMail" to "Briefpost",
                    "boardMembership" to "Vorstands-/Transparenzregister",
                    "auditLog" to "Prüfpfad",
                    "backupOperations" to "-Restore- oder -Datenexport-Vorgang",
                    "dsgvoCompliance" to "DSGVO-Compliance der Organisation",
                    "agreementTexts" to "Veröffentlichung der Registrierungstexte",
                    "crowdfunding" to "Crowdfunding",
                    "politician" to "Politiker-Profile und Politiker-Ranking",
                    "auction" to "Auktionen",
                    "sessions" to "Anmeldesitzungen",
                    "oidc_guest_federation" to "Föderierter Gastzugang",
                    "conference" to "Videokonferenzen",
                    "conferenceBackgrounds" to "eigener Hintergrundbilder",
                    "memberPhoto" to "Mitgliedsfoto",
                    "attachedImages" to "Bilder zu Crowdfunding-Projekten und Auktionsangeboten",
                    "memberPublicBio" to "Öffentliche Kurzvorstellung",
                    "social_network" to "sozialen Netzwerk",
                    "payments" to "Zahlungsverkehr",
                    "crm" to "(CRM)",
                    "events" to "Veranstaltungen",
                    "memberHonors" to "Ehrungen",
                    "memberCard" to "Mitgliedsausweis",
                    "memberFamily" to "Familienmitgliedschaften",
                    "apiKeys" to "API-Schlüssel",
                    "webhookEndpoints" to "Webhooks",
                    "publicRankingConsent" to "Öffentliche Ranglisten",
                    "contributionRelief" to "Beitragsvergünstigungen",
                    "travelExpenses" to "Reisekostenabrechnungen",
                    "volunteerAllowances" to "Ehrenamts- und Übungsleiterpauschalen",
                    "vat" to "Umsatzsteuer-Voranmeldung",
                    "bank-account-fints" to "FinTS/HBCI-Live-Kontoabruf",
                    "openItems" to "Kreditoren-/Debitorenbuchhaltung",
                    "aiAssistant" to "KI-gestützte Satzungsauskunft",
                    "keycloak_login" to "Anmeldung über Keycloak",
                    "mcp" to "MCP-Zugang für KI-Agenten",
                    "articles" to "freigegebene Artikel",
                    "regionalChapter" to "Landesverband",
                    "privilegedActions" to "Vier-Augen-Freigabe",
                    "memberStatusHistory" to "Mitgliederstatistik",
                    "memberNationality" to "Staatsangehörigkeiten",
                    "encounterSpace" to "Begegnungsräume",
                    "eventCapture" to "Aufzeichnung in Veranstaltungsräumen",
                    "mailOutbox" to "System-E-Mails",
                    "tenders" to "Ausschreibungen",
                )

            // Deliberately NOT matched by their own keyword: these three LTR-economy
            // contributors are covered only by the Buchhaltungs-Punkt's umbrella "Zahlungsverkehr"/
            // "interne Verrechnung"/"Auktionen" wording, not by a domain-specific sentence of
            // their own. If that ever needs sharpening, do it deliberately -- this map exists so
            // the gap stays a documented decision, not an unnoticed one.
            val umbrellaAllowlist =
                setOf(
                    "ltrLedger",
                    "peerTransfer",
                    "priceOracleConversions",
                    // V1.9.225: the party accountability report keeps only WHO changed WHICH figure (board members, never an amount in the export);
                    // it is bookkeeping data of the organisation covered by the accounting umbrella bullet. No legal text was changed without
                    // review: if the privacy page should name it, add a keyword entry above instead.
                    "partyReport",
                    // V1.9.226: the LupaBB sync moves the MASTER DATA of members (names, address, status) that the "Stammdaten" bullet of the
                    // member administration already names; the processing is the organisation's own, manual and ADMIN-only. The privacy page
                    // is a legal text and was NOT changed without review: if it should name the sync, add a keyword entry above instead.
                    "lupabbSync",
                    // V1.9.316: the LTR recognition for attending a meeting is bookkeeping data of the organisation (who prepared and released a
                    // settlement, which line a member received), covered by the accounting umbrella bullet and retained as booking evidence. The
                    // privacy page is a legal text and was NOT changed without review: if it should name the recognition, add a keyword entry above.
                    "meeting-reward",
                    // V1.9.369: files attached to motions are content of the organisation's own governance processing (like the motion text
                    // they belong to), covered by the governance umbrella bullet. The privacy page is a legal text and was NOT changed
                    // without review: if it should name the attachments, add a keyword entry above instead.
                    "motionAttachments",
                    // V1.9.377: files attached to agenda items are Sitzung documents of the organisation's own governance processing (like the
                    // agenda they belong to), covered by the governance umbrella bullet. The privacy page is a legal text and was NOT changed
                    // without review: if it should name the attachments, add a keyword entry above instead.
                    "agendaItemAttachments",
                    // V1.9.375: minority requests to convene a meeting are content of the organisation's own governance processing (like the
                    // meeting they lead to), covered by the governance umbrella bullet. The privacy page is a legal text and was NOT changed
                    // without review: if it should name them, add a keyword entry above instead.
                    "meetingMinorityRequests",
                    // V1.9.379: registered push devices (browser endpoint, sealed) of members who switch notifications on themselves; off by
                    // default. The privacy page is a legal text and was NOT changed without review: it SHOULD name push (third-party push
                    // services) before an operator switches it on -- see docs/architecture/push-notifications.adoc "Limits".
                    "pushDevices",
                    // V1.9.380: group chats (part 1a, server only, off by default, no UI yet): messages between members, memberships and
                    // reports, content of the organisation's own member communication like the direct messages, covered by the existing
                    // member communication umbrella bullet. The privacy page is a legal text and was NOT changed without review: it SHOULD
                    // name group chats before an administrator switches them on (part 1b) -- see docs/architecture/group-chat.adoc.
                    "groupChats",
                    // V1.9.387: private preparation notes of the chair and the minute taker are working material of the organisation's own
                    // governance processing (like the agenda they belong to), covered by the governance umbrella bullet; the export carries
                    // metadata only. The privacy page is a legal text and was NOT changed without review: if it should name the notes, add a
                    // keyword entry above instead.
                    "meetingPreparationNotes",
                    // V1.9.396: own notification switches, meeting answers and the notice ledger (kind, status, times) of the organisation's
                    // own meeting and voting processing, covered by the governance umbrella bullet; the notice switches are off by default.
                    // The privacy page is a legal text and was NOT changed without review: it SHOULD name notices and meeting answers
                    // before an operator switches the notices on.
                    "notifications",
                    // V1.9.402: voting proxies and written resolutions are part of the organisation's own governance processing, covered by
                    // the governance umbrella bullet; both functions are off by default. The privacy page is a legal text and was NOT
                    // changed without review: if it should name them, add a keyword entry above instead.
                    "decisionPaths",
                )

            PersonalDataRegistry.contributors.forEach { contributor ->
                val keyword = keywordBySectionKey[contributor.sectionKey]
                when {
                    keyword != null ->
                        if (!purposesSection.contains(keyword)) {
                            throw AssertionError(
                                "Privacy purposes list is missing expected keyword '$keyword' for contributor " +
                                    "'${contributor.sectionKey}' (${contributor.displayName}).",
                            )
                        }
                    contributor.sectionKey in umbrellaAllowlist -> Unit
                    else ->
                        throw AssertionError(
                            "PersonalDataContributor '${contributor.sectionKey}' (${contributor.displayName}) is " +
                                "neither textually described in the privacy purposes list nor explicitly " +
                                "allowlisted in LegalHtmlTest -- add a keyword entry (preferred) or a justified " +
                                "allowlist entry.",
                        )
                }
            }
        }

        test(
            "V1.9.105: the privacy text names the consent for the author line (lit. a, revocation, static website) and no longer says the name is never shown",
        ) {
            val text = privacy(completeLegalConfig())
            text shouldContain "freigegebene Artikel"
            text shouldContain "Art. 6 Abs. 1 lit. a DSGVO"
            text shouldContain "Art. 7 Abs. 3 DSGVO"
            text shouldContain "statischen Webseite"
            text shouldContain "ohne Ihre Einwilligung wird kein Autorenname angezeigt"
            text shouldNotContain "Ihr Name als Autor jedoch nicht angezeigt"
        }

        fun finderPrivacy(
            enabled: Boolean?,
            lang: PublicLanguage = PublicLanguage.DE,
        ): String =
            if (enabled == null) {
                privacy(completeLegalConfig(), lang)
            } else {
                LegalHtml.privacyPage(
                    legal = completeLegalConfig(),
                    baseUrl = baseUrl,
                    branding = branding,
                    lang = lang,
                    nav = PublicNavAvailability.NONE,
                    memberFinderEnabled = enabled,
                )
            }

        fun finderSection(html: String): String = html.substringAfterLast("Mitglieder-Finder (optional)").substringBefore("Empfänger")

        test("F1: without the finder (explicit false or default) the page names neither the finder nor its section") {
            for (html in listOf(finderPrivacy(false), finderPrivacy(null))) {
                html shouldNotContain "Mitglieder-Finder"
                html shouldNotContain "Mitglieder-Finder (optional)"
                html shouldNotContain "Stammtische"
            }
        }

        test(
            "F2: with the finder the page states purpose, bases, withdrawal, deletion, region, threshold, neutrality, adulthood and the review notice",
        ) {
            val html = finderPrivacy(true)
            html shouldContain "Mitglieder-Finder"
            val section = finderSection(html)
            section shouldContain "Ortsgruppe"
            section shouldContain "Stammtische"
            section shouldContain "Art. 6 Abs. 1 lit. a"
            section shouldContain "Art. 9 Abs. 2 lit. a"
            section shouldContain "jederzeit mit Wirkung für die Zukunft widerrufen"
            section shouldContain "24 Stunden"
            section shouldContain "Wird der Finder von dieser Installation abgeschaltet"
            section shouldContain "Verlassen Sie die Organisation"
            section shouldContain "spätestens 7 Tage nach ihrem Ablauf bzw. Abschluss entfernt"
            section shouldContain "ersten zwei Ziffern der Postleitzahl"
            section shouldContain "ab fünf Teilnehmenden"
            section shouldContain "beidseitiger Zustimmung"
            section shouldContain "erfährt nie, wer die Anfrage gesendet hat"
            section shouldContain "volljährig"
            section shouldContain "juristisch noch nicht geprüft"
            // the purposes list names it too (Art. 9 reason: membership and political conviction)
            html
                .substringAfter(
                    "Zwecke und Rechtsgrundlagen der Verarbeitung",
                ).substringBefore("Mitglieder-Finder (optional)") shouldContain
                "Mitglieder-Finder (freiwillig"
            section shouldContain "politische Überzeugung"
        }

        test("F3: the finder text contains no gender markers") {
            val gender = Regex("""[A-Za-zäöüß]\*in|:in\b|_in\b|/in\b|\(in\)""")
            gender.containsMatchIn(finderSection(finderPrivacy(true))) shouldBe false
        }

        test("F4: the finder text does not overstate -- no 'vollständig gelöscht', no concrete count other than the threshold") {
            val section = finderSection(finderPrivacy(true))
            section shouldNotContain "vollständig gelöscht"
            section shouldNotContain "alles gelöscht"
            section shouldNotContain "E-Mail-Benachrichtigung"
        }

        test("F5: the review notice appears exactly once as a section-note inside the finder section, and without the finder not at all") {
            val notice = "Dieser Abschnitt ist eine Vorlage und juristisch noch nicht geprüft"
            val html = finderPrivacy(true)
            html.windowed(notice.length).count { it == notice } shouldBe 1
            finderSection(html) shouldContain notice
            html shouldContain "<p class=\"section-note\">$notice"
            finderPrivacy(false) shouldNotContain notice
            // the global template disclaimer stays untouched
            html shouldContain "Diese Seite ist eine Vorlage und stellt keine Rechtsberatung dar"
        }

        test("F6: the finder section is the same German text in every language variant") {
            val de = finderSection(finderPrivacy(true, PublicLanguage.DE))
            PublicLanguage.entries.forEach { lang -> finderSection(finderPrivacy(true, lang)) shouldBe de }
            de shouldContain "Ortsgruppe"
        }
    })
