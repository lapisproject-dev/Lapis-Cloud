package network.lapis.cloud.server.dsgvo

/**
 * Single compile-time-typed source of truth for which [PersonalDataContributor] owns which
 * personal-data-bearing table — mirrors the explicit `initRpc { registerService(...) }` style in
 * `network.lapis.cloud.server.Application.module`. Export (`DsgvoService.exportManifest` / the
 * HTTP export route) and erasure (`DsgvoService.executeErasure`) both iterate [contributors]
 * inside one `transaction {}`, so a future domain area (e.g. an "events" wave) automatically
 * participates in both once it registers here.
 *
 * **This list, by itself, does not prevent rot.** Forgetting to add a new
 * [PersonalDataContributor] here compiles fine. The actual enforcement mechanism is
 * `PersonalDataCoverageTest`: it walks `information_schema` for every foreign key referencing
 * `member(id)` and asserts each `(table, column)` is inside some contributor's `coveredTables`
 * or explicitly listed in [noPersonalDataAllowlist] with a written reason. The day a later wave
 * adds e.g. `event_registration.member_id`, that test goes red until someone writes an
 * `EventPersonalData` contributor (or allowlists it) — `./gradlew clean check` enforces it, a
 * hand-maintained table list alone could not.
 */
object PersonalDataRegistry {
    val contributors: List<PersonalDataContributor> =
        listOf(
            // FIRST on purpose: erasure anonymizes member.email, and this contributor finds open mail by the member's address.
            MailOutboxPersonalData,
            // V1.9.226: BEFORE the Foundation contributor on purpose -- it reads the LupaBB person number of the member row (to put it on the
            // erasure suppression list) before that row is anonymised.
            LupaBbPersonalData,
            FoundationPersonalData,
            ContributionPersonalData,
            DocumentPersonalData,
            CommunicationPersonalData,
            GroupChatPersonalData,
            GovernancePersonalData,
            MotionAttachmentPersonalData,
            AgendaItemAttachmentPersonalData,
            MeetingPreparationNotePersonalData,
            LtrPersonalData,
            ElectionPersonalData,
            DecisionPathsPersonalData,
            SystemicConsensusPersonalData,
            AccountingPersonalData,
            PostalMailPersonalData,
            BoardMembershipPersonalData,
            AuditLogPersonalData,
            BackupOperationPersonalData,
            DsgvoCompliancePersonalData,
            AgreementTextPersonalData,
            CrowdfundingPersonalData,
            PeerTransferPersonalData,
            PriceOraclePersonalData,
            PoliticianPersonalData,
            AuctionPersonalData,
            PushDevicePersonalData,
            NotificationPersonalData,
            SessionPersonalData,
            RegistrationPersonalData,
            PrivilegedActionPersonalData,
            MemberStatusHistoryPersonalData,
            MemberNationalityPersonalData,
            OidcGuestPersonalData,
            ConferencePersonalData,
            SocialNetworkPersonalData,
            PaymentsPersonalData,
            DunningPersonalData,
            PublicRankingConsentPersonalData,
            ApiKeyPersonalData,
            WebhookPersonalData,
            CrmPersonalData,
            EventPersonalData,
            MemberHonorPersonalData,
            MemberFamilyPersonalData,
            ContributionReliefPersonalData,
            TravelExpensePersonalData,
            VolunteerAllowancePersonalData,
            VatPersonalData,
            BankAccountFinTsPersonalData,
            OpenItemPersonalData,
            MemberCardPersonalData,
            AiAssistantPersonalData,
            KeycloakLinkPersonalData,
            McpPersonalData,
            ArticlePersonalData,
            ConferenceBackgroundPersonalData,
            CarpoolPersonalData,
            RegionalChapterPersonalData,
            MemberPhotoPersonalData,
            MemberPublicBioPersonalData,
            PollPersonalData,
            EncounterSpacePersonalData,
            // V1.9.144: the member finder (consent events, requests, blocks).
            MemberFinderPersonalData,
            // V1.9.201: tenders (bids, awards, acceptances).
            TenderPersonalData,
            // V1.9.156: the capture-consent proofs of event rooms (retained, no name, no clock time).
            EventCapturePersonalData,
            // V1.9.222: pictures a member uploaded to a crowdfunding project or an auction (hard erasure, files included).
            AttachedImagePersonalData,
            PartgReportPersonalData,
            // V1.9.246: actions (responsible persons, contributions, signals, reports, tasks).
            ActivismPersonalData,
            // V1.9.297: bulletin-board notices (own notices, boosts on them and their pictures erased; own boosts on others' notices retained).
            NoticePersonalData,
            // V1.9.304: the "who has answered" markers of a running room poll (deleted when the poll ends and on erasure).
            RoomPollPersonalData,
            // V1.9.316: the LTR recognition for attending a Sitzung (proposals, confirmations, settlements, lines; all retained as booking evidence).
            MeetingRewardPersonalData,
            // V1.9.375: minority requests to convene a Sitzung (creator and supporters; links cut on erasure, rows kept as committee record).
            MeetingMinorityPersonalData,
        )

    /**
     * Welle V1.4.2 "Interessenten-/Sympathisanten-CRM" -- tables whose PK IS a DSGVO subject
     * (`member`, now also `crm_contact`). Feeds `PersonalDataCoverageTest`'s
     * `information_schema` FK walk: every table with an FK to ANY of these must be covered by a
     * contributor or explicitly listed in [noPersonalDataAllowlist] (or, for the non-member case
     * specifically, [knownUncoveredSubjectRoots]).
     */
    val subjectRootTables: Set<String> = setOf("member", "crm_contact")

    /**
     * Tables that carry PII of a data subject who is NOT a member, have NO FK to `member(id)`,
     * and are therefore invisible to [subjectRootTables]'s FK walk -- each with a written reason
     * AND the wave that is expected to close the gap (checked by `PersonalDataCoverageTest`).
     * Every entry here must also appear in [nonMemberPiiTables] (checked structurally, see that
     * test) -- this map exists so a genuine, deliberate gap stays visible and testgeprüft instead
     * of living only in a KDoc comment nobody re-reads.
     */
    val knownUncoveredSubjectRoots: Map<String, String> =
        mapOf(
            "external_donor" to
                "Welle V0.5.1. Traegt PII eines Nicht-Mitglieds (Name/Anschrift), hat bewusst keinen " +
                "member-FK und faellt daher aus dem Auskunfts-/Loeschframework heraus. Bewusst in " +
                "dieser Welle (V1.4.2) NICHT funktional angefasst -- Vollausbau bleibt V0.5.4. " +
                "Sichtbar gemacht, nicht geschlossen.",
            "event_registration" to
                "Welle V1.4.3.1. Traegt PII eines Nicht-Mitglieds (Gastname/-E-Mail) fuer eine " +
                "Anmeldung ohne member_id, hat fuer diesen Fall keinen member-FK und faellt daher " +
                "aus dem Auskunfts-/Loeschframework heraus. Ein Selbstbedienungs-Auskunfts-/" +
                "Loeschpfad fuer Gaeste sowie eine automatische Aufbewahrungsfrist sind fuer " +
                "V1.4.3.2 vorgesehen. Seit V1.9.204 traegt die Zeile auch die optionale Nachricht " +
                "eines Gastes an die Veranstalter (freier Text, derselbe Personenbezug). " +
                "Sichtbar gemacht, nicht geschlossen.",
            "bank_statement_line" to
                "Welle V1.4.5.1. Traegt PII eines Nicht-Mitglieds (Auftraggebername, IBAN-Suffix) " +
                "aus einem Bankkontoauszug, hat fuer diesen Fall keinen member-FK und faellt daher " +
                "aus dem Auskunfts-/Loeschframework heraus. GoBD-/AO-Aufbewahrung (10 Jahre) steht " +
                "einer Loeschung ohnehin entgegen. Sichtbar gemacht, nicht geschlossen.",
            "open_item" to
                "Welle V1.4.15. Traegt PII eines Nicht-Mitglieds (counterparty_name, die Gegenpartei " +
                "eines Kreditoren-/Debitorenpostens), hat fuer dieses Feld keinen eigenen Subjekt-FK " +
                "und faellt daher aus dem Auskunfts-/Loeschframework heraus (die member-FKs " +
                "created_by_member_id/cancelled_by_member_id sind separat ueber OpenItemPersonalData " +
                "abgedeckt -- das betrifft nur den Akteur, nicht die Gegenpartei). GoBD-/AO-" +
                "Aufbewahrung (10 Jahre) steht einer Loeschung ohnehin entgegen -- wortgleiche " +
                "Begruendung wie bank_statement_line. Sichtbar gemacht, nicht geschlossen.",
            "mail_outbox" to
                "Welle V1.9.81. Die dauerhafte System-Mail-Warteschlange traegt Empfaenger-Adressen auch von " +
                "Nicht-Mitgliedern (z. B. ein Gast, der sich fuer eine Veranstaltung anmeldet), hat keinen member-FK " +
                "und keine Subjekt-Wurzel fuer Gaeste -- MailOutboxPersonalData deckt Mitglieder und CRM-Kontakte ab " +
                "(Hash-Abgleich, nur OFFENE Zeilen), nicht aber einen Gast ohne Mitgliedschaft. Gemildert durch " +
                "Verschluesselung im Ruhezustand, 30 Minuten Verfallsdauer der Sicherheits-Mails und Loeschung von " +
                "Payload und Hash beim Abschluss jeder Zeile. Ein Gast-Auskunfts-/Loeschpfad ist nicht vorgesehen. " +
                "Sichtbar gemacht, nicht geschlossen.",
            "partg_report_large_donor" to
                "Welle V1.9.269. PII Dritter (Name, Anschrift, Jahressumme ueber 10.000 EUR) fuer den gesonderten " +
                "Ausweis B nach § 25 Abs. 3 PartG, laut Konzept 10 Jahre aufzubewahren; kein member-FK. Auskunft und " +
                "Loeschung erfolgen nur ueber den Vorstand: Zeile ansehen oder loeschen im Reiter 'Ausweise'. Ein " +
                "Betroffenen-Selbstbedienungsweg ist nicht vorgesehen, eine Loeschroutine nach Fristablauf folgt mit R6. " +
                "Seit V1.9.293 (R5b) kann eine Zeile ueber source_donor_key (M:<Mitglied>) auf ein Mitglied verweisen: solche " +
                "Zeilen sind ueber die Auskunft des Mitglieds abgedeckt (Abschnitt listedInStatementB), Zeilen mit X:-Schluessel " +
                "und von Hand erfasste Zeilen bleiben die dokumentierte Luecke. " +
                "Sichtbar gemacht, nicht geschlossen.",
            "partg_report_sponsor" to
                "Welle V1.9.283. PII Dritter (Name, Anschrift) der Sponsoren fuer den gesonderten Ausweis C des " +
                "Rechenschaftsberichts; kein member-FK. Gespeichert werden ALLE Sponsoren, auch die unter beiden Grenzen " +
                "(750 EUR einzeln, 6.000 EUR im Jahr), weil die Jahressumme sonst nicht berechenbar ist; der Hinweis P09 " +
                "macht diese Zeilen sichtbar, damit der Vorstand sie loeschen kann. Auskunft und Loeschung nur ueber den " +
                "Vorstand im Reiter 'Ausweise'; eine Loeschroutine nach Fristablauf folgt mit R6. Sichtbar gemacht, " +
                "nicht geschlossen.",
            "partg_report_version" to
                "Welle V1.9.291. Festgehaltene Fassung des Rechenschaftsberichts als kanonisches JSON; enthaelt eine Kopie " +
                "der Ausweise B und C und damit PII Dritter (Name, Anschrift, Betrag) ohne member-FK. Aufbewahrung; " +
                "Loeschung nur ueber die ADMIN-Routine nach Fristablauf (Mindestfrist 10 Jahre, beide Jahre), Auskunft " +
                "nur ueber den Vorstand. Eine Loeschanfrage einer betroffenen Person wird mit dem Aufbewahrungsgrund " +
                "beantwortet (Rechtsgrundlage vom Verantwortlichen zu bestaetigen). Sichtbar gemacht, nicht geschlossen.",
            "partg_reviewer_invitation" to
                "Welle V1.9.310 (R6b). Die E-Mail-Adresse einer Pruefperson (ein Dritter ohne Konto) steht in invitee_email, " +
                "ohne member-FK. Sie wird 90 Tage nach dem Ende der Einladung auf NULL gesetzt (PartgReviewerRetentionPoller) " +
                "und kann vom Vorstand sofort geloescht werden (eraseReviewerEmail, beendet auch die Sitzungen). Auskunft nur " +
                "ueber den Vorstand; ein Selbstbedienungsweg fuer die Pruefperson ist nicht vorgesehen. Sitzung und " +
                "Nutzungsliste enthalten nur Hashes, Ids und Zeiten, keine IP. Sichtbar gemacht, nicht geschlossen.",
            "partg_report_sponsoring_entry" to
                "Welle V1.9.283. Einzelne Leistung eines Sponsors (Datum, Betrag, Zweck als Freitext) und damit " +
                "personenbezogene Daten Dritter ueber den Sponsor; kein member-FK. Wird zusammen mit dem Sponsor " +
                "geloescht (partg_report_sponsor). Sichtbar gemacht, nicht geschlossen.",
        )

    /**
     * Kuratiert: jede Tabelle mit PII eines NICHT-Mitglieds. Jede muss entweder in
     * [subjectRootTables] (als eigene Subjekt-Wurzel, wie `crm_contact`) ODER in
     * [knownUncoveredSubjectRoots] (dokumentierte Luecke, wie `external_donor`) stehen -- niemals in
     * beiden, niemals in keinem (siehe `PersonalDataCoverageTest`'s Test C).
     */
    internal val nonMemberPiiTables: Set<String> =
        setOf(
            "external_donor",
            "crm_contact",
            "event_registration",
            "bank_statement_line",
            "open_item",
            "mail_outbox",
            "partg_report_large_donor",
            "partg_report_sponsor",
            "partg_report_sponsoring_entry",
            "partg_report_version",
            "partg_reviewer_invitation",
        )

    /**
     * Tables that are not covered by a [PersonalDataContributor] on purpose, each with a written
     * reason — checked by `PersonalDataCoverageTest` alongside [contributors]. `member` itself is
     * *not* listed here: it is covered by [FoundationPersonalData.coveredTables] even though it
     * is the PK side, not the FK side, of every relationship (see that object's KDoc).
     */
    val noPersonalDataAllowlist: Map<String, String> =
        mapOf(
            "membership_tier" to "Pure product definition (fee amount/interval), no personal data.",
            "organization_settings" to
                "One row of instance settings. Its only link to a member is `meeting_invitation_statute_ack_by` (V1.9.374): the " +
                "administrator who confirmed that the statute allows an invitation by e-mail -- a compliance record of the organisation " +
                "(id and time, no other data), kept while the switch can be on.",
            "carpool_teaser_tombstone" to
                "A withdrawn carpool hint: only the keyed HMAC pseudonym of the hint (not derivable or linkable without the " +
                "server key), the partner scope and a life of at most 14 days. No member id, no trip id, no place, no text. " +
                "Written before the trip is erased (see CarpoolPersonalData).",
            "carpool_received_hint" to
                "A pseudonymous FOREIGN hint (the day, two postcode digits, the HMAC pseudonym of its origin, the " +
                "signature of the origin): no " +
                "member, no trip, no contact, no place text of this organisation. Life until the day of departure. " +
                "Whether the exchange needs " +
                "an agreement between the organisations (Art. 26 GDPR) is NOT clarified (see docs/architecture/dsgvo.adoc).",
            "carpool_received_tombstone" to
                "A local block against re-importing a withdrawn foreign hint: pseudonym and origin host only, until two days after the departure.",
            "auction_teaser_snapshot" to
                "The last published state of a shared auction: the keyed HMAC pseudonym of the hint, a revision counter " +
                "and the shown price. " +
                "No member id, no bidder, no text. A snapshot without consent is deleted 14 days after its last change (retention in AuctionPullPoller).",
            "auction_teaser_tombstone" to
                "A withdrawn auction hint: only the keyed HMAC pseudonym (not derivable or linkable without the server " +
                "key), the partner scope and a short life. No member id, no auction id, no title, no amount. " +
                "Written FIRST when a seller is erased (AuctionPersonalData.eraseMember), then the consent ends.",
            "auction_received_hint" to
                "A pseudonymous FOREIGN auction hint (title, price, end, the HMAC pseudonym of its origin, the " +
                "signature of the origin): no member, no bidder, no payment data, no contact. Life until the auction ends.",
            "auction_received_tombstone" to
                "A local block against re-importing a withdrawn or hidden foreign hint: pseudonym and origin host only.",
            "document_folder" to "Pure organizational structure, no personal data.",
            "committee" to "Pure organizational structure, no personal data.",
            "vote_option" to
                "The basket (option) itself has no member FK -- only the vote_ballot rows staked " +
                "into it carry personal data (see GovernancePersonalData).",
            "election_option" to
                "The option itself has no member FK -- only the associated election_candidacy row " +
                "(one hop further, see ElectionPersonalData) carries personal data.",
            "election_ballot_selection" to
                "The selection row has no member FK of its own -- it only resolves to a member via " +
                "election_ballot (two hops further, see ElectionPersonalData), and there only on " +
                "the non-secret path.",
            "systemic_consensus_resistance" to
                "The resistance value itself has no member FK of its own -- it only resolves to a " +
                "member via systemic_consensus_ballot (two hops further, see " +
                "SystemicConsensusPersonalData), and there only on the non-secret path.",
            "erasure_request" to
                "Manages the erasure process itself and references members only by UUID. Persists " +
                "after erasure as a procedural record (see dsgvo.adoc).",
            "dsgvo_audit_log" to
                "Deliberately NOT covered by the erasure walk: references the subject only by UUID, " +
                "accountability (Art. 5(2) GDPR) is its own legal basis for retention. See " +
                "dsgvo.adoc \"Audit log data protection\".",
            "price_oracle_config" to
                "Pure single-row oracle policy (anchor/peg/TTL/thresholds), no member FK, no personal data.",
            "price_oracle_snapshot" to
                "Welle Preishistorie. Reine Kurs-Zeitreihe des Price-Oracles (Anker, Waehrung, Medianpreis, " +
                "Quellen-Ids, Zeitstempel) -- kein Mitglieds-FK, kein Personenbezug; dieselbe Einstufung wie " +
                "price_oracle_config.",
            "price_oracle_snapshot_source" to
                "V1.9.324. Raw source values behind a price snapshot (source id, price, timestamp, included flag) -- no member FK, " +
                "no personal data; same classification as price_oracle_snapshot.",
            "oidc_guest_login_event" to
                "Forensic security-monitoring log, deliberately no member FK (references the subject only " +
                "by an unconstrained UUID) -- same accountability-is-its-own-legal-basis treatment as " +
                "dsgvo_audit_log. Never appears in the information_schema FK walk (no real FK exists), " +
                "listed here purely for documentation -- see 25-oidc-guest-federation.kuml.kts file header.",
            "social_post_erasure" to
                "Welle V1.1.5. Manages the (post-bezogener Art.-17-)erasure process itself and " +
                "references members only by UUID (requested_by/subject_member_id/decided_by). " +
                "Persists after execution as a procedural record -- same posture as erasure_request " +
                "for the mitglieds-bezogenen Pfad. Andernfalls waere ein Loeschantrag durch seine " +
                "eigene Ausfuehrung loeschbar.",
            "webhook_delivery" to
                "Welle V1.3.2 Webhooks (ausgehend). Traegt nur Entitaets-UUIDs und Zustellmetadaten, " +
                "keinen Mitglieds-FK -- die referenzierte Entitaets-UUID selbst ist bereits ueber die " +
                "jeweilige Fach-Tabelle abgedeckt (z. B. GovernancePersonalData fuer eine Resolution-Id).",
            "accounting_export_connection" to
                "Welle V1.4.5.3 lexoffice-Live-Anbindung. zero_vat_acknowledged_by referenziert " +
                "ausschliesslich, WER die 0-%-USt-Quittung fuer eine Anbieter-Verbindung abgezeichnet " +
                "hat -- ein reiner Rechenschaftspflicht-Vorgang (Art. 5(2) DSGVO), keine Daten UEBER " +
                "diese Person. Das Anbieter-Token selbst ist kein Mitglieds-PII, sondern ein " +
                "SecretBox-versiegeltes Organisations-Credential.",
            "accounting_export_run" to
                "Welle V1.4.5.3 lexoffice-Live-Anbindung. started_by referenziert ausschliesslich, WER " +
                "einen Export-Lauf gestartet hat -- dieselbe Rechenschaftspflicht-Einstufung wie " +
                "accounting_export_connection oben. Die exportierten Belege selbst tragen keine " +
                "Mitglieds-PII (useCollectiveContact = true, kein contactId/contactName, siehe " +
                "docs/architecture/accounting-export-lexoffice.adoc).",
            "accounting_export_category_map" to
                "Welle V1.4.5.3 lexoffice-Live-Anbindung. mapped_by referenziert ausschliesslich, WER " +
                "eine Konto-Kategorie-Zuordnung gepflegt hat -- dieselbe Rechenschaftspflicht-" +
                "Einstufung wie accounting_export_connection/accounting_export_run oben. Die Zeile " +
                "selbst bildet eine reine Konto-zu-Kategorie-Abbildung ohne jeden Mitgliedsbezug.",
            "bank_account" to
                "Welle V1.4.14 Mehrere Bankkonten. created_by referenziert ausschliesslich, WER ein " +
                "Bankkonto angelegt hat -- ein reiner Rechenschaftspflicht-Vorgang (Art. 5(2) DSGVO), " +
                "keine Daten UEBER diese Person. Die Zeile selbst traegt die eigenen Bankdaten der " +
                "Organisation (IBAN/BIC/Bankname), kein Mitglieds-PII -- gleiche Einstufung wie " +
                "accounting_export_connection oben. Welle V1.4.14 Wave 2 FinTS/HBCI-Live-Kontoabruf " +
                "ergaenzt fints_activated_by (derselbe Rechenschaftspflicht-Bezug wie created_by) " +
                "sowie SecretBox-versiegelte fints_user_id_ciphertext/fints_pin_ciphertext -- ein " +
                "SecretBox-versiegeltes Organisations-Credential, kein Mitglieds-PII, gleiche " +
                "Einstufung wie accounting_export_connection.token_ciphertext.",
            "poll_option" to
                "Welle V1.9.30 Umfragen. Der Antwortoption-Text hat keinen Mitglieds-FK -- nur " +
                "poll/poll_participation (siehe PollPersonalData) tragen Personenbezug. V1.9.41: auch der " +
                "optionale Erklaertext (explanation) ist Text des Erstellers ohne Mitglieds-FK.",
            "poll_response" to
                "Welle V1.9.30 Umfragen. BEWUSST ohne Mitglieds-FK und ohne Zeitspalte: die Antwort ist " +
                "anonym, sie ist von poll_participation (WER hat geantwortet) durch Tabellentrennung " +
                "entkoppelt -- eine Zuordnung zu einem Mitglied ist weder moeglich noch gewollt, ein " +
                "Export/Loeschpfad pro Mitglied existiert daher nicht (siehe 61-poll.kuml.kts und " +
                "docs/architecture/polls.adoc).",
            "poll_response_rating" to
                "Welle V1.9.41 Umfragen-Konsensieren. BEWUSST ohne Mitglieds-FK und ohne Zeitspalte, " +
                "an poll_response gekoppelt, die selbst anonym ist: die Bewertung (Widerstand je Option) " +
                "ist keinem Mitglied zuordenbar, ein Export/Loeschpfad pro Mitglied existiert daher nicht.",
            "conference_room_poll" to
                "Welle V1.9.304 Raum-Umfragen. Keine Personen-Spalte: weder wer die Umfrage gestartet noch wer sie beendet hat " +
                "wird gespeichert (der Akteur steht im Audit-Log). Die Frage ist Moderationstext der Organisation.",
            "conference_room_poll_option" to
                "Welle V1.9.304 Raum-Umfragen. Der Antwortoption-Text hat keinen Mitglieds-FK.",
            "conference_room_poll_answer" to
                "Welle V1.9.304 Raum-Umfragen. BEWUSST ohne Mitglieds-FK, ohne Zeitspalte und mit zufaelliger Id: die Antwort ist " +
                "anonym, von conference_room_poll_voted (WER hat geantwortet, siehe RoomPollPersonalData) durch Tabellentrennung " +
                "entkoppelt -- ein Export/Loeschpfad pro Mitglied existiert daher nicht (siehe 82-conference-room-poll.kuml.kts).",
        )

    init {
        val owners = mutableMapOf<String, PersonalDataContributor>()
        for (contributor in contributors) {
            for (table in contributor.coveredTables) {
                val tableName = table.tableName
                val existingOwner = owners[tableName]
                check(existingOwner == null) {
                    "Table '$tableName' is covered by both '${existingOwner?.sectionKey}' and " +
                        "'${contributor.sectionKey}' PersonalDataContributor -- each table may be " +
                        "covered by exactly one contributor."
                }
                owners[tableName] = contributor
            }
        }
    }

    /** Every table name (lowercase, matching Exposed's [org.jetbrains.exposed.v1.core.Table.tableName]) any contributor owns. */
    fun coveredTableNames(): Set<String> = contributors.flatMap { it.coveredTables }.map { it.tableName }.toSet()
}
