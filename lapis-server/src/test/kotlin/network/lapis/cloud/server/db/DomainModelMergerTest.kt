package network.lapis.cloud.server.db

import dev.kuml.codegen.m2m.TransformContext
import dev.kuml.codegen.m2m.TransformResult
import dev.kuml.codegen.m2m.exposed.UmlToExposedViaErmScriptTransformer
import dev.kuml.core.model.DiagramType
import dev.kuml.core.model.KumlDiagram
import dev.kuml.profile.KumlStereotypeApplication
import dev.kuml.profile.erm.ErmProfileNames
import dev.kuml.uml.TagValue
import dev.kuml.uml.UmlAssociation
import dev.kuml.uml.UmlAssociationEnd
import dev.kuml.uml.UmlClass
import dev.kuml.uml.UmlProperty
import dev.kuml.uml.UmlTypeRef
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Unit tests for [DomainModelMerger] — see that object's KDoc for the full algorithm rationale.
 *
 * Mirrors [CodegenParitySeedTest]'s call pattern for the real-file integration test (test 1), and
 * uses small hand-built [KumlDiagram]s (no `.kuml.kts` script evaluation needed) for the
 * synthetic unit tests (tests 2-4), since [DomainModelMerger.merge] only depends on the plain
 * [dev.kuml.core.model.KumlDiagram]/[UmlClass]/[UmlAssociation] data model, not on script
 * evaluation.
 */
class DomainModelMergerTest :
    FunSpec({

        // ── Test 1: merging the real 22 domain scripts ───────────────────────────────────

        test(
            "merging the real domain scripts succeeds and the uml-to-erm -> erm-to-exposed chain " +
                "produces exactly one Table file per distinct table name",
        ) {
            val scriptFiles =
                requireNotNull(KumlModelLoader.kumlSourceDir.listFiles { f -> f.name.endsWith(".kuml.kts") }) {
                    "kUML source dir not found or not a directory: ${KumlModelLoader.kumlSourceDir.absolutePath}"
                }.sortedBy { it.name }
            // Welle V1.4.14 "Mehrere Bankkonten" -- was 47, now 48 with the addition of
            // 47-bank-account.kuml.kts. Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung" -- was
            // 48, now 49 with the addition of 48-open-item.kuml.kts. Welle V1.4.3.4
            // "Raumverwaltung für Veranstaltungen" -- was 49, now 50 with the addition of
            // 49-event-room.kuml.kts. Welle V1.4.3.5 "Catering-Management für Veranstaltungen" --
            // was 50, now 51 with the addition of 50-event-catering.kuml.kts. Welle V1.4.3.7
            // "Helfer-/Schichtplanung für Veranstaltungen" -- was 51, now 52 with the addition of
            // 51-event-volunteer.kuml.kts. Welle "Digitaler Mitgliedsausweis (PDF)" -- was 52, now
            // 53 with the addition of 52-member-card.kuml.kts. Welle V1.6.1 "KI-Fundament + Pilot
            // Satzungs-Q&A" -- was 53, now 54 with the addition of 53-ai-assistant.kuml.kts. Welle
            // V1.8.1 "MCP-Server für Mitglieder-Agenten (Fundament, lesend)" -- was 54, now 55 with
            // the addition of 54-mcp-server.kuml.kts. Welle V1.4.34 "Nachrichten-/Artikel-Modul mit
            // redaktionellem Workflow" -- was 55, now 56 with the addition of
            // 55-articles.kuml.kts. Welle V1.9.4 "private Hintergrundbild-Uploads für
            // Videokonferenzen" -- was 56, now 57 with the addition of
            // 56-conference-background.kuml.kts (renumbered from 55 during the merge of both
            // waves, which had independently claimed "55-"). Welle V1.9.12 "Mitfahrzentrale" --
            // was 57, now 58 with the addition of 57-carpool.kuml.kts. Welle V1.9.13
            // "Gliederungsverwaltung (Landesverbände)" -- was 58, now 59 with the addition of
            // 58-regional-chapter.kuml.kts. Welle V1.9.19 "Mitglieder-Foto" -- was 59, now 60 with
            // the addition of 59-member-photo.kuml.kts. Welle V1.9.20 "Öffentliche Seiten" -- was 60,
            // now 61 with the addition of 60-member-public-bio.kuml.kts. Welle V1.9.30 "Umfragen auf
            // LTR-Basis" -- was 61, now 62 with the addition of 61-poll.kuml.kts. Welle V1.9.56 "E-Mail-Aenderung
            // absichern" -- was 62, now 63 with the addition of 62-member-email-change.kuml.kts.
            // Welle V1.9.57 "Admin-Peer-Schutz" -- was 63, now 64 with the addition of 63-privileged-action-request.kuml.kts.
            // Welle V1.9.59 "Mitgliederzahlen ueber Zeit" -- was 64, now 65 with the addition of 64-member-status-history.kuml.kts.
            // Welle V1.9.61 "Begegnungsraum" -- was 65, now 66 with the addition of 65-encounter-space.kuml.kts.
            // Welle V1.9.81 "E-Mail-Stundenbudget" -- was 66, now 67 with the addition of 66-mail-outbox.kuml.kts.
            // Welle V1.9.113 "Online-Teilnahme an Veranstaltungen" -- was 67, now 68 with the addition of 67-event-online.kuml.kts.
            // Welle V1.9.121 "Land und Staatsangehoerigkeit als Auswahlliste" -- was 68, now 69 with the addition of 68-member-nationality.kuml.kts.
            // Welle V1.9.129 "Video-Overlays" -- was 69, now 70 with the addition of 69-video-overlay.kuml.kts.
            // Welle V1.9.134 "Vertragstexte" -- was 70, now 71 with the addition of 70-agreement-texts.kuml.kts.
            // Welle V1.9.143 "Kanzel-Aufzeichnung" -- was 71, now 72 with the addition of 71-pulpit-recording.kuml.kts.
            // Welle V1.9.144 "Mitglieder-Finder" -- was 72, now 73 with the addition of 72-member-finder.kuml.kts.
            // Welle V1.9.156 "Aufzeichnung in Veranstaltungsraeumen" -- now 74 with the addition of 73-event-capture.kuml.kts.
            // Welle V1.9.201 "Ausschreibungen" -- now 75 with the addition of 74-tender.kuml.kts.
            // Welle V1.9.222 "Bildergalerie" -- now 76 with the addition of 75-image-gallery.kuml.kts.
            // Welle V1.9.225 "Rechenschaftsbericht (PartG)" -- now 77 with the addition of 76-partg-report.kuml.kts.
            // Welle V1.9.226 "LupaBB-Abgleich" -- now 78 with the addition of 77-lupabb-sync.kuml.kts.
            // Welle V1.9.237 "Neue Nachricht" -- now 79 with the addition of 78-direct-message-block.kuml.kts.
            // Welle V1.9.244 "Partnerserver P1" -- now 80 with the addition of 79-partner-servers.kuml.kts.
            // Welle V1.9.246 "Aktionen A1" -- now 81 with the addition of 80-activism.kuml.kts.
            // Welle V1.9.297 "Schwarzes Brett" -- now 82 with the addition of 81-bulletin-board.kuml.kts.
            // Welle V1.9.304 "Raum-Umfragen" -- now 83 with the addition of 82-conference-room-poll.kuml.kts.
            // Welle V1.9.316 "LTR-Anerkennung fuer Sitzungsteilnahme" -- now 84 with the addition of 83-meeting-reward.kuml.kts.
            // Welle V1.9.328 "Spende als eigene Entitaet" -- now 85 with the addition of 84-donation.kuml.kts.
            // Welle V1.9.342 "Uebersetzung oeffentlicher Inhalte" -- now 86 with the addition of 85-content-translation.kuml.kts.
            // V1.9.378 -- now 87 with the addition of 86-invitation-consent.kuml.kts.
            // V1.9.380 -- now 89 with the addition of 88-group-chat.kuml.kts (V1.9.379: 88 with 87-push.kuml.kts).
            // V1.9.387 -- now 90 with the addition of 89-meeting-preparation-note.kuml.kts.
            // V1.9.396 -- now 91 with the addition of 90-notifications.kuml.kts.
            scriptFiles shouldHaveSize 91

            val diagrams = scriptFiles.map { KumlModelLoader.loadUmlDiagram(it) }

            val merged = DomainModelMerger.merge(diagrams = diagrams)

            // 47 distinct `"tableName" to "..."` values across the 13 .kuml.kts files (verified by
            // grepping `grep -oh '"tableName" to "[a-z_]*"' lapis-server/src/main/kuml/*.kuml.kts |
            // sort -u | wc -l`; 71 total «Entity» declarations minus 24 cross-domain-stub
            // duplicates: member appears in 12 files (11 dropped, every domain stubs it),
            // motion/meeting/resolution each appear in 4 files (3 dropped each), committee appears
            // in 3 files (2 dropped), document and membership_tier each appear in 2 files (1
            // dropped each) -> 11+3+3+3+2+1+1 = 24 dropped. 10-accounting.kuml.kts (V0.3.1) is what
            // pushed member's count up by one file (its own Member stub) versus the pre-V0.3.1
            // 22-dropped baseline; it adds 4 real tables (ledger_account/journal_entry/posting from
            // V0.3.1, plus cost_center added in V0.3.6) and does not touch
            // motion/meeting/resolution/committee/document at all.
            // 11-organization-settings.kuml.kts (V0.4.1) adds exactly one more real table
            // (organization_settings), with NO cross-domain Member stub at all (no FK to member) --
            // so it contributes +1 «Entity» declaration and +0 drops versus the V0.3.1 baseline
            // above (44 -> 45).
            // 12-postal-mail.kuml.kts (V0.4.2) adds exactly one more real table
            // (postal_delivery_log), WITH its own cross-domain Member stub (it has an FK to
            // member) -- so it contributes +2 «Entity» declarations (the stub + the real table)
            // and +1 drop (the stub merges into the existing member entity) versus the V0.4.1
            // baseline above (45 -> 46).
            // 10-accounting.kuml.kts (V0.5.1 §25 PartG) adds exactly one more real table
            // (external_donor) on top of its own already-counted Member stub -- so it contributes
            // +1 «Entity» declaration and +0 drops versus the V0.4.2 baseline above (46 -> 47).
            // 13-transparenzregister.kuml.kts (V0.5.2 §20 GwG) adds exactly two more real tables
            // (board_membership, transparenzregister_reminder), WITH its own cross-domain Member
            // stub (it has an FK to member) -- so it contributes +3 «Entity» declarations (the stub
            // + the two real tables) and +1 drop (the stub merges into the existing member entity)
            // versus the V0.5.1 baseline above (47 -> 49).
            // 14-audit-log.kuml.kts (V0.5.3 GoBD-Revisionssicherheit) adds exactly two more real
            // tables (audit_log_chain_state, audit_log_entry), WITH its own cross-domain Member
            // stub (it has an FK to member via audit_log_entry.actor_member_id) -- so it
            // contributes +3 «Entity» declarations (the stub + the two real tables) and +1 drop
            // (the stub merges into the existing member entity) versus the V0.5.2 baseline above
            // (49 -> 51).
            // 15-backup-export.kuml.kts (V0.5.4 Backup-/Restore-/Datenexport-Garantie) adds exactly
            // one more real table (backup_operation_log), WITH its own cross-domain Member stub (it
            // has an FK to member via backup_operation_log.actor_member_id) -- so it contributes +2
            // «Entity» declarations (the stub + the one real table) and +1 drop (the stub merges
            // into the existing member entity) versus the V0.5.3 baseline above (51 -> 52).
            // 16-dsgvo-compliance.kuml.kts (V0.5.5 DSGVO-Vollausbau) adds exactly four more real
            // tables (processing_agreement, technical_organizational_measure,
            // data_protection_impact_assessment, data_breach_incident), WITH its own cross-domain
            // Member AND Document stubs (processing_agreement.document_id FKs to document) -- so it
            // contributes +6 «Entity» declarations (2 stubs + 4 real tables) and +2 drops (both
            // stubs merge into the already-existing member/document entities) versus the V0.5.4
            // baseline above (52 -> 56).
            // 08-ltr-balance.kuml.kts's V0.6.1 re-modelling (ltr_balance -> ltr_ledger_entry) does
            // NOT change the distinct-table-name count versus the V0.5.5 baseline above: still
            // exactly one real table plus its own Member stub, only the table's internal shape
            // changed (see that file's own header).
            // 17-crowdfunding.kuml.kts (V0.6.1 Internes Crowdfunding) adds exactly four more real
            // tables (crowdfunding_project, crowdfunding_reaction, crowdfunding_distribution,
            // crowdfunding_submission_gate), WITH its own cross-domain Member stub (submitter_
            // member_id/reviewed_by on crowdfunding_project, member_id on crowdfunding_reaction,
            // triggered_by on crowdfunding_distribution all resolve through it) -- so it
            // contributes +5 «Entity» declarations (the stub + 4 real tables) and +1 drop (the
            // stub merges into the already-existing member entity) versus the V0.5.5 baseline
            // above (56 -> 60).
            // 18-peer-transfer.kuml.kts (V0.6.3 direkte LTR-Peer-to-Peer-Uebertragung) adds exactly
            // one more real table (peer_transfer), WITH its own cross-domain Member stub
            // (sender_member_id/recipient_member_id/initiated_by all resolve through it) -- so it
            // contributes +2 «Entity» declarations (the stub + the one real table) and +1 drop (the
            // stub merges into the already-existing member entity) versus the V0.6.1 baseline
            // above (60 -> 61).
            // 19-price-oracle.kuml.kts (V0.6.5 Price-Oracle fuer die Anker-Bindung) adds exactly two
            // more real tables (price_oracle_config, price_oracle_conversion), WITH its own
            // cross-domain Member stub (price_oracle_conversion.member_id/created_by resolve
            // through it) -- so it contributes +3 «Entity» declarations (the stub + 2 real tables)
            // and +1 drop (the stub merges into the already-existing member entity) versus the
            // V0.6.3 baseline above (61 -> 63).
            // 20-politician.kuml.kts (V0.6.4 Politiker-Profile und Politiker-Ranking; renumbered
            // from its original 19-politician.kuml.kts to 20 when merged onto master alongside
            // V0.6.5, since both waves independently claimed the next-free slot 19 off the same
            // V0.6.3 base) adds exactly three more real tables (politician_profile,
            // politician_reaction, politician_weight_snapshot), WITH its own cross-domain Member
            // stub (member_id/granted_by_member_id/revoked_by_member_id on politician_profile,
            // rater_member_id on politician_reaction, computed_by_member_id on
            // politician_weight_snapshot all resolve through it) -- so it contributes +4 «Entity»
            // declarations (the stub + 3 real tables) and +1 drop (the stub merges into the
            // already-existing member entity) versus the V0.6.5 baseline above (63 -> 66).
            // 21-auction.kuml.kts (V0.6.2 LTR-Auktion) adds exactly three more real tables
            // (auction, auction_bid, auction_compliance_acknowledgment), WITH its own cross-domain
            // Member stub (seller_member_id/winner_member_id on auction, bidder_member_id on
            // auction_bid, acknowledged_by_member_id on auction_compliance_acknowledgment all
            // resolve through it) -- so it contributes +4 «Entity» declarations (the stub + 3 real
            // tables) and +1 drop (the stub merges into the already-existing member entity) versus
            // the V0.6.4 baseline above (66 -> 69).
            // 22-session.kuml.kts (V0.7.1 Authentifizierung) adds exactly one more real table
            // (session), WITH its own cross-domain Member stub (session.member_id resolves through
            // it) -- so it contributes +2 «Entity» declarations (the stub + the one real table) and
            // +1 drop (the stub merges into the already-existing member entity) versus the V0.6.2
            // baseline above (69 -> 70).
            // 23-registration.kuml.kts (V0.7.2 Beitritts-/Registrierungs-Workflow) adds exactly two
            // more real tables (membership_agreement_acknowledgment, password_reset_token), WITH
            // its own cross-domain Member stub (both tables' member_id resolve through it) -- so it
            // contributes +3 «Entity» declarations (the stub + 2 real tables) and +1 drop (the stub
            // merges into the already-existing member entity) versus the V0.7.1 baseline above
            // (70 -> 72).
            // 24-federation.kuml.kts (V0.8.1 Federation-Grundgerüst) adds exactly four more real
            // tables (federation_actor_key, federation_relationship, federation_relationship_event,
            // federation_inbox_delivery_log), WITH NO cross-domain Member stub at all -- none of the
            // four tables have any FK to member (the federated Actor is the organization itself, not
            // a Member; federation_relationship_event's only FK is same-file, to
            // federation_relationship) -- so it contributes +4 «Entity» declarations and +0 drops
            // versus the V0.7.2 baseline above (72 -> 76).
            // 25-oidc-guest-federation.kuml.kts (V0.8.2 OIDC-Gastzugang-Federation) adds exactly
            // nine more real tables (oidc_signing_key, oidc_client_registration,
            // oidc_client_redirect_uri, oidc_authorization_code, oidc_issued_token,
            // oidc_home_server_registration, oidc_rp_login_attempt, oidc_guest_profile,
            // oidc_guest_login_event), WITH its own cross-domain Member stub
            // (oidc_authorization_code.member_id/oidc_issued_token.member_id/
            // oidc_guest_profile.member_id all resolve through it; oidc_guest_login_event.member_id
            // is deliberately a plain, non-FK column, see that file's own header) -- so it
            // contributes +10 «Entity» declarations (the stub + 9 real tables) and +1 drop (the
            // stub merges into the already-existing member entity) versus the V0.8.1 baseline
            // above (76 -> 85).
            // 26-trust-anchor.kuml.kts (V0.8.3 Trust-Anchor-Governance) adds exactly four more real
            // tables (trust_anchor_signing_key, trust_anchor_pool_member, trusted_external_anchor,
            // trust_anchor_event), WITH NO cross-domain Member stub at all -- none of the four
            // tables have any FK to member (Trust-Anchor governance is entirely server-to-server/
            // organization-level, same reasoning 24-federation.kuml.kts's own four tables already
            // established) -- so it contributes +4 «Entity» declarations and +0 drops versus the
            // V0.8.2 baseline above (85 -> 89).
            // 27-conference.kuml.kts (V1.0 Videokonferenzen, Wave 1) adds exactly two more real
            // tables (conference_room, conference_participation), WITH its own cross-domain Member
            // stub (conference_room.created_by_member_id/conference_participation.member_id both
            // resolve through it) -- so it contributes +3 «Entity» declarations (the stub + 2 real
            // tables) and +1 drop (the stub merges into the already-existing member entity) versus
            // the V0.8.3 baseline above (89 -> 91).
            // 28-conference-recording.kuml.kts (V1.0 Videokonferenzen, Wave 2 "Aufzeichnung") adds
            // exactly two more real tables (conference_recording, conference_recording_track), WITH
            // THREE cross-domain stubs (Member, ConferenceRoom, Document -- conference_recording
            // has FKs to all three: started_by_member_id, room_id, document_id) -- so it
            // contributes +5 «Entity» declarations (3 stubs + 2 real tables) and +3 drops (all
            // three stubs merge into the already-existing member/conference_room/document
            // entities) versus the V1.0-Wave-1 baseline above (91 -> 93).
            // 29-conference-streaming.kuml.kts (V1.0 Videokonferenzen, Wave 3 "Externes Streaming")
            // adds exactly three more real tables (conference_stream_destination, conference_stream,
            // conference_stream_target), WITH TWO cross-domain stubs (Member, ConferenceRoom --
            // conference_stream_destination.created_by_member_id/conference_stream
            // .started_by_member_id resolve through Member, conference_stream.room_id resolves
            // through ConferenceRoom; unlike Wave 2, streaming never produces a Dokumentenablage
            // row, so there is no Document stub here) -- so it contributes +5 «Entity» declarations
            // (2 stubs + 3 real tables) and +2 drops (both stubs merge into the already-existing
            // member/conference_room entities) versus the V1.0-Wave-2 baseline above (93 -> 96).
            // 30-conference-guest-access.kuml.kts (V1.0 Videokonferenzen, Wave 5 "Föderations-
            // Gastbeitritt") adds exactly one more real table
            // (conference_guest_consent_acknowledgment), WITH TWO cross-domain stubs (Member,
            // ConferenceRoom -- conference_guest_consent_acknowledgment.member_id/room_id resolve
            // through them) -- so it contributes +3 «Entity» declarations (2 stubs + 1 real table)
            // and +2 drops (both stubs merge into the already-existing member/conference_room
            // entities) versus the V1.0-Wave-3 baseline above (96 -> 97).
            // 31-conference-breakout.kuml.kts (V1.0 Videokonferenzen, Wave 6 "Breakout-Räume") adds
            // exactly two more real tables (conference_breakout_room, conference_breakout_assignment),
            // WITH TWO cross-domain stubs (Member, ConferenceRoom --
            // conference_breakout_room.parent_room_id/created_by_member_id and
            // conference_breakout_assignment.breakout_room_id/member_id resolve through them) -- so
            // it contributes +4 «Entity» declarations (2 stubs + 2 real tables) and +2 drops (both
            // stubs merge into the already-existing member/conference_room entities) versus the
            // V1.0-Wave-5 baseline above (97 -> 99).
            // 23-registration.kuml.kts (V0.11.0 FRIEND self-registration) adds exactly two more real
            // tables (friend_terms_acknowledgment, friend_email_verification_token) on top of its
            // pre-existing membership_agreement_acknowledgment/password_reset_token entities, both
            // resolving member_id through the SAME already-existing Member stub this file already
            // contributes -- so no new stub, no new drop, just +2 real-table «Entity» declarations
            // versus the V1.0-Wave-6 baseline above (99 -> 101).
            // 32-social-network.kuml.kts (Soziales Netzwerk, Welle V1.1.1 "Fundament & Post-Kern")
            // adds exactly one more real table (social_post), WITH its own cross-domain Member stub
            // (social_post.author_member_id resolves through it) -- so it contributes +2 «Entity»
            // declarations (the stub + the one real table) and +1 drop (the stub merges into the
            // already-existing member entity) versus the V0.11.0 baseline above (101 -> 102).
            // 32-social-network.kuml.kts (Soziales Netzwerk, Welle V1.1.2 "Kommentarbaum, Boosts,
            // rekursive Gesamtgewichtung") adds exactly one more real table (social_post_boost) --
            // NO new cross-domain stub this time: social_post_boost.post_id resolves through the
            // already-real SocialPost entity and social_post_boost.member_id resolves through the
            // already-existing Member stub from the V1.1.1 entry above -- so it contributes +1
            // «Entity» declaration (just the one real table, no stub, no drop) versus the
            // V1.1.1 baseline above (102 -> 103).
            // 32-social-network.kuml.kts (Soziales Netzwerk, Welle V1.1.5 "Moderation, DSA-Melde-
            // Mechanismus, DSGVO-Content-Hard-Delete") adds exactly two more real tables
            // (social_post_report, social_post_erasure) -- NO new cross-domain stub: both resolve
            // their member-referencing columns through the already-existing Member stub from the
            // V1.1.1 entry above, and social_post_report/-erasure's post_id resolves through the
            // already-real SocialPost entity -- so it contributes +2 «Entity» declarations (the two
            // real tables, no stub, no drop) versus the V1.1.2 baseline above (103 -> 105).
            // 11-organization-settings.kuml.kts (Zahlungsverkehr, Welle V1.2.1 "Zahlungs-Fundament")
            // adds no new real table, but gains its FIRST cross-domain stub (id-only LedgerAccount,
            // for the three new payment-account-mapping FKs) -- the stub dedups into the already-real
            // ledger_account entity 10-accounting.kuml.kts declared earlier (alphabetically before
            // this file) -- so it contributes +1 «Entity» declaration (the stub) and +1 drop, net 0
            // change to distinctTableNames (105 -> 105).
            // 33-payments.kuml.kts (Zahlungsverkehr, Welle V1.2.1 "Zahlungs-Fundament") adds exactly
            // one more real table (payment_transaction), WITH THREE cross-domain stubs (Member,
            // Contribution, JournalEntry -- payment_transaction.member_id/contribution_id/
            // journal_entry_id resolve through them) -- all three dedup into already-real entities
            // (00-foundation.kuml.kts's member, 01-contribution.kuml.kts's contribution,
            // 10-accounting.kuml.kts's journal_entry) -- so it contributes +4 «Entity» declarations
            // (3 stubs + 1 real table) and +3 drops versus the V1.1.5 baseline above (105 -> 106).
            // 33-payments.kuml.kts also declares sepa_compliance_acknowledgment and
            // payment_gateway_compliance_acknowledgment (the two opt-in-gate acknowledgment tables,
            // see file header "Compliance-gate acknowledgment tables") -- both real tables, NO new
            // stub (both resolve acknowledged_by_member_id through the SAME Member stub already
            // counted above) -- so +2 more «Entity» declarations, no drop, versus the previous line
            // (106 -> 108).
            // Welle V1.2.2 "SEPA-Lastschriftmandate" (vault "sepa_v1.2.2_plan.md") adds FOUR more
            // real tables to 33-payments.kuml.kts (sepa_mandate/sepa_debit_batch/sepa_debit_item/
            // sepa_return), plus a Document stub in that same file (dedups into 02-document.kuml.kts's
            // already-real document entity, +1 drop) and a SepaMandate stub in
            // 01-contribution.kuml.kts (for contribution.sepaMandateId, dedups into 33-payments.
            // kuml.kts's own now-real sepa_mandate entity, +1 more drop) -- net +6 «Entity»
            // declarations (4 real tables + 2 stubs), 2 drops, versus the V1.2.1 baseline above
            // (108 -> 112).
            // 34-dunning.kuml.kts (Zahlungsverkehr, Welle V1.2.7 "Automatisiertes Mahnwesen") adds
            // exactly three more real tables (dunning_level, dunning_notice,
            // dunning_compliance_acknowledgment), WITH FOUR cross-domain stubs (Member, Contribution,
            // Document, PostalDeliveryLog -- all four already real by this point: member/
            // contribution/document/postal_delivery_log) -- so it contributes +7 «Entity»
            // declarations (4 stubs + 3 real tables) and 4 drops (all four stubs dedup into the
            // already-existing entities) versus the V1.2.2 baseline above (112 -> 115).
            // 35-public-ranking-consent.kuml.kts (V1.3.0 "Öffentliche Transparenz-Startseite") adds
            // exactly one more real table (public_ranking_consent_event), WITH its own cross-domain
            // Member stub (public_ranking_consent_event.member_id resolves through it) -- so it
            // contributes +2 «Entity» declarations (the stub + the one real table) and +1 drop (the
            // stub dedups into the already-existing member entity) versus the V1.2.7 baseline above
            // (115 -> 116).
            // Zahlungsverkehr, Welle V1.2.8 "PSP-Checkout (Stripe)" (GitHub Issue #6) adds exactly two
            // more real tables to 33-payments.kuml.kts (payment_checkout_session/psp_webhook_event) --
            // no new cross-domain stubs (both entities' own FKs -- Member/Contribution -- resolve
            // through stubs already declared earlier in the same file) -- so it contributes +2
            // «Entity» declarations (both real tables), no drop, versus the V1.3.0 baseline above
            // (116 -> 118).
            // Welle V1.3.1 "API-Fundament, lesend" adds 36-api-key.kuml.kts's one real table
            // (api_key) plus an id-only Member stub (same cross-domain-stub pattern as
            // 35-public-ranking-consent.kuml.kts) -- +2 «Entity» declarations, +1 drop (the stub
            // dedups into the already-existing member entity), net +1 distinct table name versus
            // the V1.2.8 baseline above (118 -> 119).
            // Welle V1.3.2 "Webhooks" (ausgehend) adds 37-webhook.kuml.kts's TWO real tables
            // (webhook_endpoint, webhook_delivery), WITH TWO cross-domain stubs (Member, ApiKey --
            // webhook_endpoint's three member FKs resolve through Member, webhook_endpoint.api_key_id
            // resolves through ApiKey) -- both stubs dedup into already-real entities
            // (00-foundation.kuml.kts's member, 36-api-key.kuml.kts's api_key) -- so it contributes
            // +4 «Entity» declarations (2 stubs + 2 real tables) and 2 drops, net +2 distinct table
            // names versus the V1.3.1 baseline above (119 -> 121).
            // Welle V1.4.2 "Interessenten-/Sympathisanten-CRM" adds 38-crm.kuml.kts's TWO real
            // tables (crm_contact, crm_interaction), WITH TWO cross-domain stubs (Member,
            // ExternalDonor -- crm_contact.member_id/created_by and crm_interaction.recorded_by
            // resolve through Member, crm_contact.external_donor_id resolves through ExternalDonor)
            // -- both stubs dedup into already-real entities (00-foundation.kuml.kts's member,
            // 10-accounting.kuml.kts's external_donor) -- so it contributes +4 «Entity»
            // declarations (2 stubs + 2 real tables) and 2 drops, net +2 distinct table names versus
            // the V1.3.2 baseline above (121 -> 123).
            // Welle V1.4.3.1 "Veranstaltungen: Kernschleife + Anmeldegebuehren-Zahlung" adds
            // 39-events.kuml.kts's TWO real tables (event, event_registration), WITH its own
            // cross-domain Member stub (event.created_by/event_registration.member_id resolve
            // through it) -- the stub dedups into the already-real member entity -- so it
            // contributes +3 «Entity» declarations (the stub + 2 real tables) and 1 drop, net +2
            // distinct table names versus the V1.4.2 baseline above (123 -> 125). 33-payments
            // .kuml.kts also gains its own id-only EventRegistration stub (for
            // paymentCheckoutSession.eventRegistrationId) -- it dedups into 39-events.kuml.kts's
            // now-real event_registration entity (the fuller declaration always wins as canonical,
            // regardless of file processing order -- see DomainModelMerger KDoc step 3 "most
            // attributes wins"), so it contributes +1 «Entity» declaration and +1 drop, net 0
            // change to distinctTableNames.
            // Welle V1.4.5.1 "Kontoauszugs-Import (CSV/MT940)" adds 40-bank-statement.kuml.kts's TWO
            // real tables (bank_statement_import, bank_statement_line), WITH THREE cross-domain
            // stubs (Member, Contribution, PaymentTransaction -- all three FK targets used by
            // bank_statement_import.uploaded_by / bank_statement_line.matched_contribution_id /
            // .payment_transaction_id / .resolved_by) -- all three stubs dedup into already-real
            // entities (member/contribution/payment_transaction) -- so it contributes +5 «Entity»
            // declarations (3 stubs + 2 real tables) and 3 drops, net +2 distinct table names versus
            // the V1.4.3.1 baseline above (125 -> 127).
            // Welle V1.4.4.3 "Mitgliederlebenszyklus: Ehrungsverwaltung" adds
            // 41-member-honor.kuml.kts's ONE real table (member_honor), WITH its own cross-domain
            // Member stub (member_honor.member_id/recorded_by both resolve through it) -- the stub
            // dedups into the already-real member entity -- so it contributes +2 «Entity»
            // declarations (the stub + 1 real table) and 1 drop, net +1 distinct table name versus
            // the V1.4.5.1 baseline above (127 -> 128).
            // Welle V1.4.4.4 "Familienmitgliedschaften" adds 42-member-family.kuml.kts's TWO real
            // tables (member_family, member_family_link), WITH its own cross-domain Member stub
            // (member_family.created_by/member_family_link.member_id/.linked_by all resolve
            // through it) -- the stub dedups into the already-real member entity -- so it
            // contributes +3 «Entity» declarations (the stub + 2 real tables) and 1 drop, net +2
            // distinct table names versus the V1.4.4.3 baseline above (128 -> 130).
            // Welle V1.4.5.3 "lexoffice-Live-Anbindung" adds 43-accounting-export.kuml.kts's FOUR
            // real tables (accounting_export_connection, accounting_export_run,
            // accounting_export_item, accounting_export_category_map), WITH THREE cross-domain
            // stubs (Member, JournalEntry, LedgerAccount) -- all three stubs dedup into already-real
            // entities (member/journal_entry/ledger_account) -- so it contributes +7 «Entity»
            // declarations (3 stubs + 4 real tables) and 3 drops, net +4 distinct table names versus
            // the V1.4.4.4 baseline above (130 -> 134).
            // Welle V1.4.10 "Beitragsvergünstigungen" adds 44-contribution-relief.kuml.kts's ONE
            // real table (contribution_relief_request), WITH THREE cross-domain stubs (Member,
            // Contribution, MembershipTier) -- all three stubs dedup into already-real entities
            // (member/contribution/membership_tier) -- so it contributes +4 «Entity» declarations
            // (3 stubs + 1 real table) and 3 drops, net +1 distinct table name versus the
            // V1.4.5.3 baseline above (134 -> 135).
            // Welle V1.4.11 "Reisekostenabrechnung für Vorstand und Funktionsträger" adds
            // 45-travel-expense.kuml.kts's THREE real tables (travel_expense_report,
            // travel_expense_line, travel_expense_receipt), WITH TWO cross-domain stubs (Member,
            // JournalEntry) -- both stubs dedup into already-real entities (member/journal_entry)
            // -- so it contributes +5 «Entity» declarations (2 stubs + 3 real tables) and 2 drops,
            // net +3 distinct table names versus the V1.4.10 baseline above (135 -> 138).
            // Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale" adds
            // 46-volunteer-allowance.kuml.kts's TWO real tables (volunteer_allowance_payment,
            // volunteer_allowance_self_declaration), WITH TWO cross-domain stubs (Member,
            // JournalEntry) -- both stubs dedup into already-real entities (member/journal_entry)
            // -- so it contributes +4 «Entity» declarations (2 stubs + 2 real tables) and 2 drops,
            // net +2 distinct table names versus the V1.4.11 baseline above (138 -> 140).
            // Welle V1.4.13 "USt-Voranmeldung (Nachweishilfe)" -- +1 new real table
            // (vat_compliance_acknowledgment, 140 -> 141). posting.vat_rate/vat_amount and
            // organization_settings.vat_enabled/is_kleinunternehmer are new columns on already-real
            // tables, no new Table file for either.
            // Welle V1.4.14 "Mehrere Bankkonten" adds 47-bank-account.kuml.kts's ONE real table
            // (bank_account), WITH its own cross-domain Member stub (bank_account.created_by
            // resolves through it, dedups into the already-real member entity, +1 drop) -- so it
            // contributes +2 «Entity» declarations (the stub + the real table) and +1 drop, net +1
            // distinct table name versus the V1.4.13 baseline above (141 -> 142). 40-bank-statement
            // .kuml.kts also gains its own id-only BankAccount stub (for
            // bankStatementImport.bankAccountId) -- it dedups into 47-bank-account.kuml.kts's
            // now-real bank_account entity (the fuller declaration always wins as canonical,
            // regardless of file processing order), so it contributes +1 «Entity» declaration and
            // +1 drop, net 0 change to distinctTableNames.
            // Welle V1.4.14 Wave 2 "FinTS/HBCI-Live-Kontoabruf" adds ONE new real table
            // (bank_account_fints_acknowledgment, its own two cross-domain stubs -- BankAccount and
            // Member -- both dedup into already-real entities, net +1 distinct table name versus
            // the Wave 1 baseline above (142 -> 143). bank_account's eleven new fintsXxx columns are
            // new columns on an already-real table, no new Table file.
            // Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung" adds 48-open-item.kuml.kts's FIVE
            // real tables (open_item, open_item_netting, open_item_settlement,
            // receivable_dunning_level, receivable_dunning_notice), WITH FIVE cross-domain stubs
            // (Member, JournalEntry, CrmContact, Document, LedgerAccount) -- all five dedup into
            // already-real entities (member/journal_entry/crm_contact/document/ledger_account) --
            // so it contributes +10 «Entity» declarations (5 stubs + 5 real tables) and 5 drops,
            // net +5 distinct table names versus the V1.4.14-Wave-2 baseline above (143 -> 148).
            // Welle V1.4.3.4 "Raumverwaltung für Veranstaltungen" adds 49-event-room.kuml.kts's ONE
            // real table (event_room), WITH TWO cross-domain stubs (Member, Event -- both dedup
            // into already-real entities: 00-foundation.kuml.kts's member and 39-events.kuml.kts's
            // event) -- so it contributes +3 «Entity» declarations (2 stubs + 1 real table) and 2
            // drops, net +1 distinct table name. 39-events.kuml.kts also gains its own id-only
            // EventRoom stub (for event.roomId) -- it dedups into 49-event-room.kuml.kts's now-real
            // event_room entity (the fuller declaration always wins as canonical, regardless of
            // file processing order), so it contributes +1 «Entity» declaration and +1 drop, net 0
            // change to distinctTableNames -- versus the V1.4.15 baseline above (148 -> 149).
            // Welle V1.4.3.5 "Catering-Management für Veranstaltungen" adds
            // 50-event-catering.kuml.kts's ONE real table (event_catering_order), WITH TWO
            // cross-domain stubs (Member, Event -- both dedup into already-real entities:
            // 00-foundation.kuml.kts's member and 39-events.kuml.kts's event) -- so it contributes
            // +3 «Entity» declarations (2 stubs + 1 real table) and 2 drops, net +1 distinct table
            // name. Unlike the Room wave, `event` itself gains NO new column/stub addendum here --
            // event_catering_order.event_id is an ordinary 1:n FK, not a new column on `event` --
            // versus the V1.4.3.4 baseline above (149 -> 150).
            // Welle V1.4.3.7 "Helfer-/Schichtplanung für Veranstaltungen" adds
            // 51-event-volunteer.kuml.kts's TWO real tables (event_volunteer_shift,
            // event_volunteer_signup), WITH TWO cross-domain stubs (Member, Event -- both dedup
            // into already-real entities: 00-foundation.kuml.kts's member and
            // 39-events.kuml.kts's event) -- so it contributes +4 «Entity» declarations (2 stubs +
            // 2 real tables) and 2 drops, net +2 distinct table names versus the V1.4.3.5 baseline
            // above (150 -> 152).
            // Welle "Price-Oracle-Preishistorie" adds 19-price-oracle.kuml.kts's ONE new real table
            // (price_oracle_snapshot), with NO new cross-domain stub (the file's existing Member
            // stub is reused) -- so it contributes +1 «Entity» declaration and 0 drops, net +1
            // distinct table name versus the V1.4.3.7 baseline above (152 -> 153).
            // Welle "Digitaler Mitgliedsausweis (PDF)" adds 52-member-card.kuml.kts's TWO real
            // tables (member_number_sequence, member_card_code), WITH ONE cross-domain Member stub
            // (dedups into the already-real 00-foundation.kuml.kts member entity) -- so it
            // contributes +3 «Entity» declarations (1 stub + 2 real tables) and 1 drop, net +2
            // distinct table names versus the price-oracle baseline above (153 -> 155).
            // Welle V1.6.1 "KI-Fundament + Pilot Satzungs-Q&A" adds 53-ai-assistant.kuml.kts's FIVE
            // real tables (ai_knowledge_release, ai_knowledge_index_state, ai_knowledge_chunk,
            // ai_member_opt_in, ai_call_audit), WITH THREE cross-domain stubs (Member, Document,
            // DocumentVersion -- all dedup into already-real entities) -- so it contributes +8
            // «Entity» declarations (3 stubs + 5 real tables) and 3 drops, net +5 distinct table
            // names versus the member-card baseline above (155 -> 160).
            // Welle V1.8.1 "MCP-Server für Mitglieder-Agenten (Fundament, lesend)" adds
            // 54-mcp-server.kuml.kts's TWO real tables (mcp_member_block, mcp_tool_call_audit),
            // WITH ONE cross-domain Member stub (dedups into the already-real member entity) -- so
            // it contributes +3 «Entity» declarations (1 stub + 2 real tables) and 1 drop, net +2
            // distinct table names versus the ai-assistant baseline above (160 -> 162).
            // Welle V1.8.2 "MCP-Server: Schreibwerkzeuge" adds 54-mcp-server.kuml.kts's ONE more
            // real table (mcp_post_draft), WITH ONE cross-domain SocialPost stub (for
            // mcp_post_draft.released_post_id -- dedups into 32-social-network.kuml.kts's
            // already-real social_post entity) -- so it contributes +2 «Entity» declarations (the
            // stub + the one real table) and 1 drop, net +1 distinct table name versus the V1.8.1
            // baseline above (162 -> 163). social_post itself also gains one new column
            // (ai_assisted) -- a new column on an already-real table, no new Table file.
            // Welle V1.4.34 "Nachrichten-/Artikel-Modul mit redaktionellem Workflow" adds
            // 55-articles.kuml.kts's ONE new real table (article), WITH ONE cross-domain Member
            // stub (article.author_id/reviewed_by both resolve through it -- dedups into the
            // already-real member entity) -- so it contributes +2 «Entity» declarations (the stub +
            // the one real table) and 1 drop, net +1 distinct table name versus the V1.8.2
            // baseline above (163 -> 164).
            // Welle V1.9.4 "private Hintergrundbild-Uploads für Videokonferenzen" adds
            // 56-conference-background.kuml.kts's ONE real table (conference_background_image),
            // WITH ONE cross-domain Member stub (dedups into the already-real member entity) -- so
            // it contributes +2 «Entity» declarations (1 stub + 1 real table) and 1 drop, net +1
            // distinct table name versus the V1.4.34 baseline above (164 -> 165).
            // Welle V1.9.7 "SuperMailer" adds 03-communication.kuml.kts's TWO new real tables
            // (mailing_message_link, mailing_link_click), WITH NO new cross-domain stub (the
            // file's existing Member/MailingMessage/MailingDeliveryLog entities are reused) -- so
            // it contributes +2 «Entity» declarations and 0 drops, net +2 distinct table names
            // versus the V1.9.4 baseline above (165 -> 167).
            // Welle V1.4.37 "Wiederkehrende Veranstaltungen, Folgewelle (Rest)" adds
            // 39-events.kuml.kts's ONE new real table (event_series), WITH NO new cross-domain
            // stub (the file's existing Member stub is reused for event_series.created_by) -- so
            // it contributes +1 «Entity» declaration and 0 drops, net +1 distinct table name
            // versus the V1.9.7 baseline above (167 -> 168).
            // Welle V1.9.12 "Mitfahrzentrale" adds 57-carpool.kuml.kts's ONE new real table
            // (carpool_posting), WITH its own cross-domain Member stub (carpool_posting
            // .author_member_id resolves through it, dedups into the already-real member entity,
            // +1 drop) -- so it contributes +2 «Entity» declarations (the stub + the real table)
            // and +1 drop, net +1 distinct table name versus the V1.4.37 baseline above
            // (168 -> 169).
            // Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" adds 58-regional-chapter
            // .kuml.kts's TWO new real tables (regional_chapter, regional_chapter_officer), WITH
            // its own cross-domain Member stub (regional_chapter_officer.member_id/
            // granted_by_member_id resolve through it, dedups into the already-real member
            // entity, +1 drop) -- so it contributes +3 «Entity» declarations (the stub + the two
            // real tables) and +1 drop, net +2 distinct table names. 00-foundation.kuml.kts
            // ALSO gains a new RegionalChapter stub (id-only, so member.regional_chapter_id can
            // resolve within that file's own evaluation) -- +1 «Entity» declaration that dedups
            // into the SAME regional_chapter entity 58-regional-chapter.kuml.kts declares for
            // real (0 net new distinct table names, exactly the "stub declared in one file,
            // real definition in another, both dedup to one entity" shape every other
            // cross-domain stub in this codebase already exhibits -- see e.g. member itself).
            // Versus the V1.9.12 baseline above (169 -> 171).
            // Welle V1.9.19 "Mitglieder-Foto" adds 59-member-photo.kuml.kts's ONE new real table
            // (member_photo), WITH its own cross-domain Member stub (member_photo.member_id
            // resolves through it, dedups into the already-real member entity, +1 drop) -- so it
            // contributes +2 «Entity» declarations (the stub + the real table) and +1 drop, net
            // +1 distinct table name (171 -> 172).
            // Welle V1.9.20 "Öffentliche Seiten" adds 60-member-public-bio.kuml.kts's ONE new real
            // table (member_public_bio), WITH its own cross-domain Member stub (dedups into the
            // already-real member entity, +1 drop) -- net +1 distinct table name (172 -> 173).
            // The new regional_chapter columns and the widened ranking_kind column add no table.
            // Welle V1.9.30 "Umfragen auf LTR-Basis" adds 61-poll.kuml.kts's FOUR new real tables
            // (poll, poll_option, poll_participation, poll_response), WITH its own cross-domain
            // Member stub (dedups into the already-real member entity, +1 drop) -- net +4 distinct
            // table names (173 -> 177).
            // Welle V1.9.41 "Konsensieren-Modi in Umfragen" adds ONE more real table to the same script
            // (poll_response_rating), 177 -> 178.
            // Welle V1.9.56 "E-Mail-Aenderung absichern" adds 62-member-email-change.kuml.kts's ONE new real table
            // (member_email_change), WITH its own cross-domain Member stub (dedups into the already-real member
            // entity) -- net +1 distinct table name (178 -> 179).
            // Welle V1.9.57 "Admin-Peer-Schutz" adds 63-privileged-action-request.kuml.kts's ONE new real table
            // (privileged_action_request), with its own Member stub -- net +1 (179 -> 180).
            // Welle V1.9.59 "Mitgliederzahlen ueber Zeit" adds 64-member-status-history.kuml.kts's ONE new real table
            // (member_status_history), with its own Member stub -- net +1 (180 -> 181).
            // Welle V1.9.61 "Begegnungsraum" adds 65-encounter-space.kuml.kts's THREE new real tables (encounter_space,
            // encounter_space_role, encounter_consent_acknowledgment); the Member stub there and the EncounterSpace stub added to
            // 27-conference.kuml.kts both dedup into their real counterparts -- net +3 (181 -> 184).
            // Welle V1.9.81 "E-Mail-Stundenbudget" adds 66-mail-outbox.kuml.kts's THREE new real tables (mail_outbox, mail_send_slot,
            // mail_budget_lock), with no cross-domain stub at all (no FK to member) -- net +3 (184 -> 187).
            // Welle V1.9.103 "Wahl zum Amt" adds 07-election.kuml.kts's ONE new real table (election_seat_outcome) -- net +1 (187 -> 188).
            // Welle V1.9.111 "Dynamische Mailinglisten" adds 03-communication.kuml.kts's ONE new real table (mailing_list_opt_out) -- net +1 (188 -> 189).
            // Welle V1.9.112 "regelbasierte Gremien" adds 06-vote.kuml.kts's ONE new real table (vote_eligible_voter) -- net +1 (189 -> 190).
            // Welle V1.9.113 "Online-Teilnahme an Veranstaltungen" adds 67-event-online.kuml.kts's ONE new table (event_conference) -- net +1 (190 -> 191).
            // Welle V1.9.115 "umschaltbare Ansichten" adds 28-conference-recording.kuml.kts's ONE new table (conference_recording_speaker_span) -- net +1 (191 -> 192).
            // Welle V1.9.121 "Land und Staatsangehoerigkeit als Auswahlliste" adds 68-member-nationality.kuml.kts's ONE new table (member_nationality), with its own
            // Member stub -- net +1 (192 -> 193); the new `country_code` attribute of `member` in 00-foundation adds no table.
            // Welle V1.9.123 "SEPA-Ueberweisungsdatei" adds 45-travel-expense.kuml.kts's TWO new tables (travel_expense_sepa_batch, travel_expense_sepa_batch_item);
            // its bank_account stub dedups into 47-bank-account -- net +2 (193 -> 195).
            // Welle V1.9.125 "Mitfahrten" adds ONE more real table to 57-carpool.kuml.kts (carpool_participation), no new stub -- net +1 (195 -> 196).
            // Welle V1.9.129 "Video-Overlays" adds 69-video-overlay.kuml.kts's ONE new table (video_overlay_asset), no stub -- net +1 (196 -> 197).
            // Welle V1.9.134 "Vertragstexte" adds 70-agreement-texts.kuml.kts's TWO new tables (agreement_text_version, agreement_text_draft) plus an
            // id-only Member stub (dedups into the already-real member entity) -- net +2 (197 -> 199).
            // Welle V1.9.139 "Mitfahr-Nachrichten" adds TWO more real tables to 57-carpool.kuml.kts (carpool_message_thread, carpool_message), no new stub
            // -- net +2 (199 -> 201).
            // Welle V1.9.143 "Kanzel-Aufzeichnung" adds 71-pulpit-recording.kuml.kts's ONE new table (pulpit_recording_document) plus id-only
            // Document and EncounterSpace stubs (dedup into the real entities) -- net +1 (201 -> 202).
            // Welle V1.9.144 "Mitglieder-Finder" adds 72-member-finder.kuml.kts's FOUR new tables (member_finder_consent_event, member_finder_request,
            // member_finder_block, member_finder_region_band) plus an id-only Member stub (dedups into the real entity) -- net +4 (202 -> 206).
            // Welle V1.9.156 "Aufzeichnung in Veranstaltungsraeumen" -- ONE new real table (event_capture_acknowledgment) plus id-only Event and Member
            // stubs (dedup into the real entities) -- net +1 (206 -> 207).
            // Welle V1.9.198 "Reisekosten-Anlagen" -- ONE new real table (travel_expense_attachment); its
            // TravelExpenseReport/Member FKs dedup into the real entities -- net +1 (207 -> 208).
            // Welle V1.9.199 "Reisekosten-Unterlagen" -- ONE new real table (travel_expense_document); its Member FK
            // dedups into the real entity -- net +1 (208 -> 209).
            // Welle V1.9.201 "Ausschreibungen" -- FOUR new real tables (tender, tender_bid, tender_award, tender_acceptance); the Member, Motion and
            // Resolution stubs dedup into the real entities -- net +4 (209 -> 213).
            // Welle V1.9.222 "Bildergalerie" -- ONE new real table (attached_image) plus an id-only Member stub (dedups into the real
            // entity) --
            // net +1 (213 -> 214).
            // Welle V1.9.225 "Rechenschaftsbericht (PartG)" -- THREE new real tables (partg_report_position, partg_report_sheet,
            // partg_report_value); the Member and RegionalChapter stubs dedup into the real entities, net +3 (214 -> 217).
            // 77-lupabb-sync.kuml.kts (V1.9.226) adds FOUR real tables (member_lupabb_profile, lupabb_sync_config, lupabb_sync_run,
            // lupabb_sync_suppression); its Member stub dedups into the real entity, net +4 (217 -> 221).
            // 03-communication.kuml.kts (V1.9.232) adds ONE real table (mailing_message_attachment); its Member and MailingMessage stubs
            // dedup into the real entities, net +1 (221 -> 222).
            // 03-communication.kuml.kts (V1.9.233) adds ONE real table (direct_message_attachment); its Member and DirectMessage references
            // dedup into the real entities, net +1 (222 -> 223).
            // 78-direct-message-block.kuml.kts (V1.9.237) adds ONE real table (direct_message_block); its Member stub dedups, net +1 (223 -> 224).
            // 05-governance.kuml.kts (V1.9.239) adds THREE real tables (protocol_draft, protocol_draft_block, protocol_draft_task); no new stub,
            // net +3 (224 -> 227).
            // 05-governance.kuml.kts (V1.9.240) adds FOUR real tables (protocol_version, protocol_version_confirmation, protocol_version_task,
            // protocol_task_status); its new DocumentVersion stub dedups into the real entity, net +4 (227 -> 231).
            // 79-partner-servers.kuml.kts (V1.9.244) adds THREE real tables (partner_server, partner_event, partner_blocklist); no stub, net +3 (231 -> 234).
            // 79-partner-servers.kuml.kts (V1.9.245) adds ONE real table (partner_discovered_server); its PartnerServer reference dedups, net +1 (234 -> 235).
            // 80-activism.kuml.kts (V1.9.246) adds NINE real tables (activism_action, _responsible, _task, _text_block, _material_document,
            // _contribution, _signal, _report, _notice_text); the Member, CostCenter, Event and Document stubs dedup into the real entities, net +9 (235 -> 244).
            // 28-conference-recording.kuml.kts (V1.9.254) adds ONE real table (conference_recording_pause); its ConferenceRecording reference dedups, net +1 (244 -> 245).
            // 76-partg-report.kuml.kts (V1.9.269) adds FIVE real tables (partg_report_annex, _large_donor, _notes_sheet, _note, _holding); its
            // Member and RegionalChapter references dedup, net +5 (245 -> 250).
            // 76-partg-report.kuml.kts (V1.9.283) adds THREE real tables (partg_report_sponsor, _sponsoring_entry, partg_report_youth_org); its
            // PartgReportAnnex, Member and RegionalChapter references dedup, net +3 (250 -> 253).
            // 76-partg-report.kuml.kts (V1.9.287) adds ONE real table (partg_report_enterprise), net +1 (253 -> 254).
            // 58-regional-chapter.kuml.kts / 76-partg-report.kuml.kts (V1.9.289, R4a) add THREE real tables (regional_chapter_treasurer,
            // partg_account_mapping, partg_report_unit_mode); the new RegionalChapter stub in 10-accounting and the LedgerAccount stub in 76 dedup
            // into the real entities, net +3 (254 -> 257).
            // 76-partg-report.kuml.kts (V1.9.290, R5) adds FOUR real tables (partg_consolidation_sheet, partg_intra_transfer,
            // partg_donor_combination, partg_donor_combination_row); its Member, RegionalChapter and PartgReportLargeDonor references dedup,
            // net +4 (257 -> 261).
            // 76-partg-report.kuml.kts (V1.9.291, R6) adds FOUR real tables (partg_report_version_counter, partg_report_version,
            // partg_report_declaration, partg_report_deadline); its Member reference dedups, net +4 (261 -> 265).
            // 81-bulletin-board.kuml.kts (V1.9.297) adds TWO real tables (bulletin_notice, bulletin_notice_boost); its Member stub dedups, net +2 (265 -> 267).
            // 82-conference-room-poll.kuml.kts (V1.9.304) adds FOUR real tables (conference_room_poll, conference_room_poll_option, conference_room_poll_voted, conference_room_poll_answer); its Member and ConferenceRoom stubs dedup, net +4 (267 -> 271).
            // 76-partg-report.kuml.kts (V1.9.310, R6b) adds FOUR real tables (the partg_reviewer_* tables), net +4 (272 -> 276).
            // 57-carpool.kuml.kts (V1.9.313, W3) adds the real table carpool_teaser_tombstone (276 -> 277); its PartnerServer stub is a duplicate name and adds none.
            // 74-tender.kuml.kts (V1.9.308) adds ONE real table (tender_payout); its LtrLedgerEntry stub dedups into the real entity, net +1 (271 -> 272).
            // 57-carpool.kuml.kts (V1.9.314, W4) adds TWO real tables (carpool_received_hint, carpool_received_tombstone), 277 -> 279.
            // 83-meeting-reward.kuml.kts (V1.9.316) adds FIVE real tables (meeting_reward_policy, _policy_change, _committee, _settlement, _line), 279 -> 284.
            // 79-partner-servers.kuml.kts (V1.9.319, W7) adds ONE real table (partner_signing_key_hold), 284 -> 285.
            // 21-auction.kuml.kts (V1.9.320, Fiat wave a) adds TWO real tables (auction_payment_details, auction_fiat_acknowledgment), 285 -> 287.
            // 21-auction.kuml.kts (V1.9.321, Fiat wave b) adds ONE real table (auction_offer), 287 -> 288.
            // 21-auction.kuml.kts (V1.9.322, Fiat wave c) adds FOUR real tables (auction_teaser_snapshot, auction_teaser_tombstone,
            // auction_received_hint, auction_received_tombstone); its PartnerServer stub is a duplicate name and adds none, 288 -> 292.
            // 21-auction.kuml.kts (V1.9.323, Fiat wave b2) adds ONE real table (auction_offer_buyer_restriction), 292 -> 293.
            // 19-price-oracle.kuml.kts (V1.9.324, gold price at a reference date) adds TWO real tables (price_oracle_snapshot_source,
            // price_oracle_reference_rate), 293 -> 295.
            // 45-travel-expense.kuml.kts (V1.9.325, refund in LTR) adds ONE real table (travel_expense_ltr_payout); its LtrLedgerEntry, PriceOracleSnapshot and
            // PriceOracleReferenceRate stubs dedup into the real entities, 295 -> 296.
            // 84-donation.kuml.kts (V1.9.328, donation entity) adds ONE real table (donation); its Member and PaymentTransaction stubs dedup, and so does the
            // Donation stub in 19-price-oracle.kuml.kts, 296 -> 297.
            // 85-content-translation.kuml.kts (V1.9.342) adds ONE real table (content_translation), no stubs, 297 -> 298.
            // V1.9.356: event_series_extra_date (298 -> 299).
            // 05-governance.kuml.kts (V1.9.369) adds ONE real table (motion_attachment); its Motion and Member references dedup, 299 -> 300.
            // 05-governance.kuml.kts (V1.9.372) adds TWO real tables (meeting_series, meeting_series_template_item), 300 -> 302.
            // 05-governance.kuml.kts (V1.9.377) adds ONE real table (agenda_item_attachment); its AgendaItem and Member references dedup, 302 -> 303.
            // 86-invitation-consent.kuml.kts (V1.9.378) adds ONE real table (member_invitation_mail_consent), 303 -> 304.
            // 87-push.kuml.kts (V1.9.379) adds TWO real tables (push_device, push_outbox); its Member stub dedups, 304 -> 306.
            // 88-group-chat.kuml.kts (V1.9.380) adds FIVE real tables (chat_group, chat_group_message, chat_group_member, chat_group_invitation,
            // chat_group_report); its Member stub dedups, 306 -> 311.
            // 89-meeting-preparation-note.kuml.kts (V1.9.387) adds ONE real table (meeting_preparation_note); its Member, Meeting and AgendaItem stubs dedup,
            // 311 -> 312.
            // 90-notifications.kuml.kts (V1.9.396) adds THREE real tables (notice_delivery, member_notification_setting, meeting_rsvp); its
            // Member, Meeting and EventRegistration stubs dedup, 312 -> 315.
            // 05-governance.kuml.kts (V1.9.402) adds FOUR real tables (voting_proxy, written_resolution, written_resolution_eligible_voter,
            // written_resolution_ballot), 315 -> 319.
            val distinctTableNames = 319

            val result =
                UmlToExposedViaErmScriptTransformer().transform(
                    merged,
                    TransformContext(mapOf("idType" to "uuid", "package" to "network.lapis.cloud.server.db.generated.merged")),
                )
            val files =
                when (result) {
                    is TransformResult.Success -> result.output
                    is TransformResult.Failure ->
                        error(
                            "uml-to-exposed-via-erm transform failed for the merged diagram: " +
                                result.errors.joinToString("; ") { it.message },
                        )
                }

            val fileNames = files.map { it.relativePath }
            fileNames shouldHaveSize distinctTableNames
            fileNames.toSet() shouldHaveSize distinctTableNames // no duplicate kotlinObjectName-derived filenames

            fileNames shouldContainExactlyInAnyOrder
                listOf(
                    "MemberTable.kt",
                    "MemberInvitationMailConsentTable.kt",
                    "PushDeviceTable.kt",
                    "PushOutboxTable.kt",
                    "ChatGroupTable.kt",
                    "ChatGroupMessageTable.kt",
                    "ChatGroupMemberTable.kt",
                    "ChatGroupInvitationTable.kt",
                    "ChatGroupReportTable.kt",
                    "MeetingPreparationNoteTable.kt",
                    // V1.9.396 -- appended with 90-notifications.kuml.kts.
                    "NoticeDeliveryTable.kt",
                    "MemberNotificationSettingTable.kt",
                    "MeetingRsvpTable.kt",
                    // V1.9.402
                    "VotingProxyTable.kt",
                    "WrittenResolutionTable.kt",
                    "WrittenResolutionEligibleVoterTable.kt",
                    "WrittenResolutionBallotTable.kt",
                    "AccountTable.kt",
                    "MembershipTierTable.kt",
                    "ContributionTable.kt",
                    "DocumentFolderTable.kt",
                    "DocumentTable.kt",
                    "DocumentVersionTable.kt",
                    "MailingListTable.kt",
                    "MailingListSubscriptionTable.kt",
                    "MailingListOptOutTable.kt",
                    "MailingMessageTable.kt",
                    "MailingDeliveryLogTable.kt",
                    "MailingMessageLinkTable.kt",
                    "MailingMessageAttachmentTable.kt",
                    "DirectMessageAttachmentTable.kt",
                    "MotionAttachmentTable.kt",
                    "AgendaItemAttachmentTable.kt",
                    "MeetingSeriesTable.kt",
                    "MeetingSeriesTemplateItemTable.kt",
                    "MailingLinkClickTable.kt",
                    "DirectMessageTable.kt",
                    "ErasureRequestTable.kt",
                    "DsgvoAuditLogTable.kt",
                    "CommitteeTable.kt",
                    "CommitteeMembershipTable.kt",
                    "MeetingTable.kt",
                    "AgendaItemTable.kt",
                    "AttendanceTable.kt",
                    "ResolutionTable.kt",
                    "MotionTable.kt",
                    "VoteTable.kt",
                    "VoteOptionTable.kt",
                    "VoteBallotTable.kt",
                    "VoteEligibleVoterTable.kt",
                    "ElectionTable.kt",
                    "ElectionCandidacyTable.kt",
                    "ElectionOptionTable.kt",
                    "ElectionBoardMemberTable.kt",
                    "ElectionEligibleVoterTable.kt",
                    "ElectionParticipationTable.kt",
                    "ElectionTallyApprovalTable.kt",
                    "ElectionBallotTable.kt",
                    "ElectionBallotSelectionTable.kt",
                    "ElectionSeatOutcomeTable.kt",
                    "LtrLedgerEntryTable.kt",
                    "SystemicConsensusTable.kt",
                    "SystemicConsensusOptionTable.kt",
                    "SystemicConsensusEligibleVoterTable.kt",
                    "SystemicConsensusParticipationTable.kt",
                    "SystemicConsensusBallotTable.kt",
                    "SystemicConsensusResistanceTable.kt",
                    "LedgerAccountTable.kt",
                    "JournalEntryTable.kt",
                    "PostingTable.kt",
                    "CostCenterTable.kt",
                    "ExternalDonorTable.kt",
                    "OrganizationSettingsTable.kt",
                    "PostalDeliveryLogTable.kt",
                    "BoardMembershipTable.kt",
                    "TransparenzregisterReminderTable.kt",
                    "AuditLogChainStateTable.kt",
                    "AuditLogEntryTable.kt",
                    "BackupOperationLogTable.kt",
                    "ProcessingAgreementTable.kt",
                    "TechnicalOrganizationalMeasureTable.kt",
                    "DataProtectionImpactAssessmentTable.kt",
                    "DataBreachIncidentTable.kt",
                    "CrowdfundingProjectTable.kt",
                    "CrowdfundingReactionTable.kt",
                    "CrowdfundingDistributionTable.kt",
                    "CrowdfundingSubmissionGateTable.kt",
                    "PeerTransferTable.kt",
                    "PriceOracleConfigTable.kt",
                    "PriceOracleConversionTable.kt",
                    "PriceOracleSnapshotTable.kt",
                    "PriceOracleSnapshotSourceTable.kt",
                    "PriceOracleReferenceRateTable.kt",
                    "TravelExpenseLtrPayoutTable.kt",
                    "DonationTable.kt",
                    "ContentTranslationTable.kt",
                    "PoliticianProfileTable.kt",
                    "PoliticianReactionTable.kt",
                    "PoliticianWeightSnapshotTable.kt",
                    "AuctionTable.kt",
                    "AuctionBidTable.kt",
                    "AuctionComplianceAcknowledgmentTable.kt",
                    "AuctionPaymentDetailsTable.kt",
                    "AuctionFiatAcknowledgmentTable.kt",
                    "AuctionOfferTable.kt",
                    "AuctionOfferBuyerRestrictionTable.kt",
                    "SessionTable.kt",
                    "MembershipAgreementAcknowledgmentTable.kt",
                    // V0.11.0 FRIEND self-registration.
                    "FriendTermsAcknowledgmentTable.kt",
                    "FriendEmailVerificationTokenTable.kt",
                    "PasswordResetTokenTable.kt",
                    "FederationActorKeyTable.kt",
                    "FederationRelationshipTable.kt",
                    "FederationRelationshipEventTable.kt",
                    "FederationInboxDeliveryLogTable.kt",
                    "OidcSigningKeyTable.kt",
                    "OidcClientRegistrationTable.kt",
                    "OidcClientRedirectUriTable.kt",
                    "OidcAuthorizationCodeTable.kt",
                    "OidcIssuedTokenTable.kt",
                    "OidcHomeServerRegistrationTable.kt",
                    "OidcRpLoginAttemptTable.kt",
                    "OidcGuestProfileTable.kt",
                    "OidcGuestLoginEventTable.kt",
                    "TrustAnchorSigningKeyTable.kt",
                    "TrustAnchorPoolMemberTable.kt",
                    "TrustedExternalAnchorTable.kt",
                    "TrustAnchorEventTable.kt",
                    "ConferenceRoomTable.kt",
                    "ConferenceParticipationTable.kt",
                    "ConferenceRecordingTable.kt",
                    "ConferenceRecordingTrackTable.kt",
                    "ConferenceRecordingSpeakerSpanTable.kt",
                    "ConferenceRecordingPauseTable.kt",
                    "ConferenceStreamDestinationTable.kt",
                    "ConferenceStreamTable.kt",
                    "ConferenceStreamTargetTable.kt",
                    "ConferenceGuestConsentAcknowledgmentTable.kt",
                    // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume".
                    "ConferenceBreakoutRoomTable.kt",
                    "ConferenceBreakoutAssignmentTable.kt",
                    // Soziales Netzwerk, Welle V1.1.1 "Fundament & Post-Kern".
                    "SocialPostTable.kt",
                    // Soziales Netzwerk, Welle V1.1.2 "Kommentarbaum, Boosts, rekursive Gesamtgewichtung".
                    "SocialPostBoostTable.kt",
                    // Soziales Netzwerk, Welle V1.1.5 "Moderation, DSA-Melde-Mechanismus,
                    // DSGVO-Content-Hard-Delete" -- zwei weitere reale Tabellen, KEIN neuer
                    // Cross-Domain-Stub (social_post_report.post_id/social_post_erasure.post_id
                    // loesen ueber die bereits reale SocialPost-Entity auf,
                    // reporter_member_id/subject_member_id/decided_by/requested_by ueber den bereits
                    // bestehenden Member-Stub aus der V1.1.1-Zeile oben) -- +2 «Entity»-Deklarationen,
                    // kein Drop, versus der V1.1.2-Baseline oben (103 -> 105).
                    "SocialPostReportTable.kt",
                    "SocialPostErasureTable.kt",
                    // Zahlungsverkehr, Welle V1.2.1 "Zahlungs-Fundament" -- one new real table
                    // (payment_transaction); its three cross-domain stubs (Member/Contribution/
                    // JournalEntry) all dedup into already-real entities, no new Table file for them.
                    "PaymentTransactionTable.kt",
                    "SepaComplianceAcknowledgmentTable.kt",
                    "PaymentGatewayComplianceAcknowledgmentTable.kt",
                    // Zahlungsverkehr, Welle V1.2.2 "SEPA-Lastschriftmandate" -- four new real
                    // tables; the Document/SepaMandate stubs added alongside them both dedup into
                    // already-real entities (document/sepa_mandate), no new Table file for them.
                    "SepaMandateTable.kt",
                    "SepaDebitBatchTable.kt",
                    "SepaDebitItemTable.kt",
                    "SepaReturnTable.kt",
                    // Zahlungsverkehr, Welle V1.2.7 "Automatisiertes Mahnwesen" -- three new real
                    // tables; the Member/Contribution/Document/PostalDeliveryLog stubs added
                    // alongside them all dedup into already-real entities, no new Table file for them.
                    "DunningLevelTable.kt",
                    "DunningNoticeTable.kt",
                    "DunningComplianceAcknowledgmentTable.kt",
                    // V1.3.0 "Öffentliche Transparenz-Startseite" -- one new real table
                    // (public_ranking_consent_event); its own cross-domain Member stub dedups into
                    // the already-real member entity, no new Table file for it.
                    "PublicRankingConsentEventTable.kt",
                    // Zahlungsverkehr, Welle V1.2.8 "PSP-Checkout (Stripe)" (GitHub Issue #6) -- two
                    // new real tables; no new cross-domain stubs (both entities' own FKs resolve
                    // through Member/Contribution stubs already declared earlier in the same file).
                    "PaymentCheckoutSessionTable.kt",
                    "PspWebhookEventTable.kt",
                    // Welle V1.3.1 "API-Fundament, lesend" -- one new real table (api_key); its own
                    // cross-domain Member stub dedups into the already-real member entity, no new
                    // Table file for it (same pattern as PublicRankingConsentEventTable above).
                    "ApiKeyTable.kt",
                    // Welle V1.3.2 "Webhooks" (ausgehend) -- two new real tables
                    // (webhook_endpoint, webhook_delivery); their Member/ApiKey cross-domain stubs
                    // both dedup into already-real entities, no new Table file for them.
                    "WebhookEndpointTable.kt",
                    "WebhookDeliveryTable.kt",
                    // Welle V1.4.2 "Interessenten-/Sympathisanten-CRM" -- two new real tables
                    // (crm_contact, crm_interaction); their Member/ExternalDonor cross-domain stubs
                    // both dedup into already-real entities, no new Table file for them.
                    "CrmContactTable.kt",
                    "CrmInteractionTable.kt",
                    // Welle V1.4.3.1 "Veranstaltungen: Kernschleife + Anmeldegebuehren-Zahlung" --
                    // two new real tables (event, event_registration); the Member cross-domain stub
                    // (39-events.kuml.kts) and the EventRegistration cross-domain stub
                    // (33-payments.kuml.kts) both dedup into already-real entities, no new Table
                    // file for either.
                    "EventTable.kt",
                    "EventRegistrationTable.kt",
                    // Welle V1.4.37 "Wiederkehrende Veranstaltungen, Folgewelle (Rest)" -- ONE new
                    // real table (event_series), no new cross-domain stub beyond the file's
                    // already-present Member stub (reused for event_series.created_by).
                    "EventSeriesTable.kt",
                    // V1.9.356 -- additional single dates of a series.
                    "EventSeriesExtraDateTable.kt",
                    // Welle V1.4.5.1 "Kontoauszugs-Import (CSV/MT940)" -- two new real tables
                    // (bank_statement_import, bank_statement_line); their Member/Contribution/
                    // PaymentTransaction cross-domain stubs all dedup into already-real entities, no
                    // new Table file for any of them.
                    "BankStatementImportTable.kt",
                    "BankStatementLineTable.kt",
                    // Welle V1.4.4.3 "Mitgliederlebenszyklus: Ehrungsverwaltung" -- one new real
                    // table (member_honor); its Member cross-domain stub dedups into the
                    // already-real member entity, no new Table file for it.
                    "MemberHonorTable.kt",
                    // Welle V1.4.4.4 "Familienmitgliedschaften" -- two new real tables
                    // (member_family, member_family_link); their Member cross-domain stub dedups
                    // into the already-real member entity, no new Table file for it.
                    "MemberFamilyTable.kt",
                    "MemberFamilyLinkTable.kt",
                    // Welle V1.4.5.3 "lexoffice-Live-Anbindung" -- four new real tables
                    // (accounting_export_connection/_run/_item/_category_map); their Member/
                    // JournalEntry/LedgerAccount cross-domain stubs all dedup into already-real
                    // entities, no new Table file for any of them.
                    "AccountingExportConnectionTable.kt",
                    "AccountingExportRunTable.kt",
                    "AccountingExportItemTable.kt",
                    "AccountingExportCategoryMapTable.kt",
                    // Welle V1.4.10 "Beitragsvergünstigungen" -- one new real table
                    // (contribution_relief_request); its Member/Contribution/MembershipTier
                    // cross-domain stubs all dedup into already-real entities, no new Table file
                    // for any of them.
                    "ContributionReliefRequestTable.kt",
                    // Welle V1.4.11 "Reisekostenabrechnung für Vorstand und Funktionsträger" --
                    // three new real tables (travel_expense_report, travel_expense_line,
                    // travel_expense_receipt); its Member/JournalEntry cross-domain stubs both
                    // dedup into already-real entities, no new Table file for either.
                    "TravelExpenseReportTable.kt",
                    "TravelExpenseLineTable.kt",
                    "TravelExpenseReceiptTable.kt",
                    // V1.9.198 (V113): report-level attachments.
                    "TravelExpenseAttachmentTable.kt",
                    // V1.9.199 (V114): organisation-wide documents.
                    "TravelExpenseDocumentTable.kt",
                    "TravelExpenseSepaBatchTable.kt",
                    "TravelExpenseSepaBatchItemTable.kt",
                    // Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale" -- two new real tables
                    // (volunteer_allowance_payment, volunteer_allowance_self_declaration); its
                    // Member/JournalEntry cross-domain stubs both dedup into already-real entities,
                    // no new Table file for either.
                    "VolunteerAllowancePaymentTable.kt",
                    "VolunteerAllowanceSelfDeclarationTable.kt",
                    // Welle V1.4.13 "USt-Voranmeldung (Nachweishilfe)" -- one new real table
                    // (vat_compliance_acknowledgment).
                    "VatComplianceAcknowledgmentTable.kt",
                    // Welle V1.4.14 "Mehrere Bankkonten" -- one new real table (bank_account); its
                    // own Member cross-domain stub, and the id-only BankAccount stub
                    // 40-bank-statement.kuml.kts gains for bank_statement_import.bank_account_id,
                    // both dedup into already-real/newly-real entities, no new Table file for
                    // either.
                    "BankAccountTable.kt",
                    // Welle V1.4.14 Wave 2 "FinTS/HBCI-Live-Kontoabruf" -- ONE new real table.
                    "BankAccountFinTsAcknowledgmentTable.kt",
                    // Welle V1.4.15 "Kreditoren-/Debitorenbuchhaltung" -- FIVE new real tables.
                    "OpenItemTable.kt",
                    "OpenItemNettingTable.kt",
                    "OpenItemSettlementTable.kt",
                    "ReceivableDunningLevelTable.kt",
                    "ReceivableDunningNoticeTable.kt",
                    // Welle V1.4.3.4 "Raumverwaltung für Veranstaltungen" -- ONE new real table
                    // (event_room); its Member/Event cross-domain stubs both dedup into
                    // already-real entities, no new Table file for either.
                    "EventRoomTable.kt",
                    // Welle V1.4.3.5 "Catering-Management für Veranstaltungen" -- ONE new real
                    // table (event_catering_order); its Member/Event cross-domain stubs both
                    // dedup into already-real entities, no new Table file for either.
                    "EventCateringOrderTable.kt",
                    // Welle V1.4.3.7 "Helfer-/Schichtplanung für Veranstaltungen" -- TWO new real
                    // tables (event_volunteer_shift, event_volunteer_signup); its Member/Event
                    // cross-domain stubs both dedup into already-real entities, no new Table file
                    // for either.
                    "EventVolunteerShiftTable.kt",
                    "EventVolunteerSignupTable.kt",
                    // Welle "Digitaler Mitgliedsausweis (PDF)" -- TWO new real tables
                    // (member_number_sequence, member_card_code); its Member cross-domain stub
                    // dedups into the already-real member entity, no new Table file for it.
                    "MemberNumberSequenceTable.kt",
                    "MemberCardCodeTable.kt",
                    // Welle V1.6.1 "KI-Fundament + Pilot Satzungs-Q&A" -- FIVE new real tables; its
                    // Member/Document/DocumentVersion cross-domain stubs all dedup into already-real
                    // entities, no new Table file for any of them.
                    "AiKnowledgeReleaseTable.kt",
                    "AiKnowledgeIndexStateTable.kt",
                    "AiKnowledgeChunkTable.kt",
                    "AiMemberOptInTable.kt",
                    "AiCallAuditTable.kt",
                    // Welle V1.8.1 "MCP-Server für Mitglieder-Agenten (Fundament, lesend)" -- TWO
                    // new real tables; its Member cross-domain stub dedups into the already-real
                    // entity, no new Table file for it.
                    "McpMemberBlockTable.kt",
                    "McpToolCallAuditTable.kt",
                    // Welle V1.8.2 "MCP-Server: Schreibwerkzeuge" -- ONE new real table; its
                    // SocialPost cross-domain stub dedups into the already-real social_post entity,
                    // no new Table file for it.
                    "McpPostDraftTable.kt",
                    // Welle V1.4.34 "Nachrichten-/Artikel-Modul mit redaktionellem Workflow" -- ONE
                    // new real table; its Member cross-domain stub dedups into the already-real
                    // entity, no new Table file for it.
                    "ArticleTable.kt",
                    // Welle V1.9.4 "private Hintergrundbild-Uploads für Videokonferenzen" -- ONE
                    // new real table; its Member cross-domain stub dedups into the already-real
                    // member entity, no new Table file for it.
                    "ConferenceBackgroundImageTable.kt",
                    // Welle V1.9.12 "Mitfahrzentrale" -- ONE new real table (carpool_posting);
                    // its Member cross-domain stub dedups into the already-real member entity, no
                    // new Table file for it.
                    "CarpoolPostingTable.kt",
                    // Welle V1.9.125 "Mitfahrten" -- ONE more real table in the same script (carpool_participation).
                    "CarpoolParticipationTable.kt",
                    "CarpoolTeaserTombstoneTable.kt",
                    "CarpoolReceivedHintTable.kt",
                    "CarpoolReceivedTombstoneTable.kt",
                    // Welle V1.9.322 "Auktionen auf Partnerservern" -- FOUR real tables in 21-auction.kuml.kts.
                    "AuctionTeaserSnapshotTable.kt",
                    "AuctionTeaserTombstoneTable.kt",
                    "AuctionReceivedHintTable.kt",
                    "AuctionReceivedTombstoneTable.kt",
                    // Welle V1.9.139 "Mitfahr-Nachrichten" -- TWO more real tables in the same script.
                    "CarpoolMessageThreadTable.kt",
                    "CarpoolMessageTable.kt",
                    // Welle V1.9.19 "Mitglieder-Foto" -- ONE new real table (member_photo); its
                    // Member cross-domain stub dedups into the already-real member entity, no
                    // new Table file for it.
                    "MemberPhotoTable.kt",
                    "MemberPublicBioTable.kt",
                    // Welle V1.9.30 "Umfragen auf LTR-Basis" -- FOUR new real tables; the Member
                    // cross-domain stub dedups into the already-real member entity, no new Table
                    // file for it.
                    "PollTable.kt",
                    "PollOptionTable.kt",
                    "PollParticipationTable.kt",
                    "PollResponseTable.kt",
                    "PollResponseRatingTable.kt",
                    // Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- TWO new real
                    // tables (regional_chapter, regional_chapter_officer); the Member cross-domain
                    // stub in 58-regional-chapter.kuml.kts AND the RegionalChapter cross-domain
                    // stub added to 00-foundation.kuml.kts both dedup into their already-real
                    // counterparts, no new Table file for either stub.
                    "RegionalChapterTable.kt",
                    "RegionalChapterOfficerTable.kt",
                    // Welle V1.9.56 "E-Mail-Aenderung absichern" -- ONE new real table (member_email_change).
                    "MemberEmailChangeTable.kt",
                    // Welle V1.9.57 "Admin-Peer-Schutz" -- ONE new real table (privileged_action_request).
                    "PrivilegedActionRequestTable.kt",
                    // Welle V1.9.59 "Mitgliederzahlen ueber Zeit" -- ONE new real table (member_status_history).
                    "MemberStatusHistoryTable.kt",
                    // Welle V1.9.61 "Begegnungsraum" -- THREE new real tables.
                    "EncounterSpaceTable.kt",
                    "EncounterSpaceRoleTable.kt",
                    "EncounterConsentAcknowledgmentTable.kt",
                    // Welle V1.9.81 "E-Mail-Stundenbudget" -- THREE new real tables.
                    "MailOutboxTable.kt",
                    "MailSendSlotTable.kt",
                    "MailBudgetLockTable.kt",
                    "EventConferenceTable.kt",
                    // Welle V1.9.121 "Land und Staatsangehoerigkeit als Auswahlliste" -- ONE new real table (member_nationality).
                    "MemberNationalityTable.kt",
                    // Welle V1.9.129 "Video-Overlays" -- ONE new real table (video_overlay_asset), no stub.
                    "VideoOverlayAssetTable.kt",
                    // Welle V1.9.134 "Vertragstexte" -- TWO new real tables (agreement_text_version, agreement_text_draft).
                    "AgreementTextVersionTable.kt",
                    "AgreementTextDraftTable.kt",
                    // Welle V1.9.143 "Kanzel-Aufzeichnung" -- ONE new real table (pulpit_recording_document), no new stub.
                    "PulpitRecordingDocumentTable.kt",
                    // Welle V1.9.144 "Mitglieder-Finder" -- FOUR new real tables, no new stub.
                    "MemberFinderConsentEventTable.kt",
                    "MemberFinderRequestTable.kt",
                    "MemberFinderBlockTable.kt",
                    "MemberFinderRegionBandTable.kt",
                    // Welle V1.9.156 "Aufzeichnung in Veranstaltungsraeumen" -- ONE new real table, no new stub.
                    "EventCaptureAcknowledgmentTable.kt",
                    // Welle V1.9.201 "Ausschreibungen" -- FOUR new real tables, no new stub.
                    "TenderTable.kt",
                    "TenderBidTable.kt",
                    "TenderAwardTable.kt",
                    "TenderAcceptanceTable.kt",
                    // Welle V1.9.308 "Ausschreibungen, Auszahlung" -- ONE new real table (tender_payout) inside 74-tender.kuml.kts; LtrLedgerEntry is a stub.
                    "TenderPayoutTable.kt",
                    "MeetingRewardPolicyTable.kt",
                    "MeetingRewardPolicyChangeTable.kt",
                    "MeetingRewardCommitteeTable.kt",
                    "MeetingRewardSettlementTable.kt",
                    "MeetingRewardLineTable.kt",
                    // Welle V1.9.222 "Bildergalerie" -- ONE new real table, no new stub.
                    "AttachedImageTable.kt",
                    // Welle V1.9.225 "Rechenschaftsbericht (PartG)" -- THREE new real tables; Member and RegionalChapter are stubs.
                    "PartgReportPositionTable.kt",
                    "PartgReportSheetTable.kt",
                    "PartgReportValueTable.kt",
                    "PartgReportAnnexTable.kt",
                    "PartgReportLargeDonorTable.kt",
                    "PartgReportNotesSheetTable.kt",
                    "PartgReportNoteTable.kt",
                    "PartgReportHoldingTable.kt",
                    "PartgReportSponsorTable.kt",
                    "PartgReportSponsoringEntryTable.kt",
                    "PartgReportYouthOrgTable.kt",
                    "PartgReportEnterpriseTable.kt",
                    "RegionalChapterTreasurerTable.kt",
                    "PartgAccountMappingTable.kt",
                    "PartgReportUnitModeTable.kt",
                    "PartgConsolidationSheetTable.kt",
                    "PartgIntraTransferTable.kt",
                    "PartgDonorCombinationTable.kt",
                    "PartgDonorCombinationRowTable.kt",
                    "PartgReportVersionCounterTable.kt",
                    "PartgReportVersionTable.kt",
                    "PartgReportDeclarationTable.kt",
                    "PartgReportDeadlineTable.kt",
                    "PartgReviewerInvitationTable.kt",
                    "PartgReviewerInvitationVersionTable.kt",
                    "PartgReviewerSessionTable.kt",
                    "PartgReviewerEventTable.kt",
                    // Welle V1.9.226 "LupaBB-Abgleich" -- FOUR new real tables; Member is a stub (its two new columns are in 00-foundation).
                    "MemberLupaBbProfileTable.kt",
                    "LupaBbSyncConfigTable.kt",
                    "LupaBbSyncRunTable.kt",
                    "LupaBbSyncSuppressionTable.kt",
                    // Welle V1.9.237 "Neue Nachricht" -- ONE new real table; Member is a stub (its new column is in 00-foundation).
                    "DirectMessageBlockTable.kt",
                    // Welle V1.9.239 "Protokollentwurf in der Sitzung" -- THREE new real tables inside 05-governance.kuml.kts, no new stub.
                    "ProtocolDraftTable.kt",
                    "ProtocolDraftBlockTable.kt",
                    "ProtocolDraftTaskTable.kt",
                    // Welle V1.9.240 "Protokoll fertigstellen" -- FOUR new real tables inside 05-governance.kuml.kts; DocumentVersion is a stub.
                    "ProtocolVersionTable.kt",
                    "ProtocolVersionConfirmationTable.kt",
                    "ProtocolVersionTaskTable.kt",
                    "ProtocolTaskStatusTable.kt",
                    "PartnerServerTable.kt",
                    "PartnerEventTable.kt",
                    "PartnerBlocklistTable.kt",
                    "PartnerDiscoveredServerTable.kt",
                    "PartnerSigningKeyHoldTable.kt",
                    // Welle V1.9.246 "Aktionen A1" -- NINE new real tables; the cross-domain references are stubs.
                    "ActivismActionTable.kt",
                    "ActivismResponsibleTable.kt",
                    "ActivismTaskTable.kt",
                    "ActivismTextBlockTable.kt",
                    "ActivismMaterialDocumentTable.kt",
                    "ActivismContributionTable.kt",
                    "ActivismSignalTable.kt",
                    "ActivismReportTable.kt",
                    "ActivismNoticeTextTable.kt",
                    // Welle V1.9.297 "Schwarzes Brett" -- TWO new real tables; Member is a stub.
                    "BulletinNoticeTable.kt",
                    "BulletinNoticeBoostTable.kt",
                    "ConferenceRoomPollTable.kt",
                    "ConferenceRoomPollOptionTable.kt",
                    "ConferenceRoomPollVotedTable.kt",
                    "ConferenceRoomPollAnswerTable.kt",
                )
        }

        // ── Test 2: stub dedup + association end remap ──────────────────────────────────

        test("a full entity and a same-table stub in another diagram merge to one class, and the stub's association end is remapped") {
            val fooFull =
                entityClass(
                    id = "a1",
                    name = "Foo",
                    tableName = "foo",
                    attributeNames = listOf("id", "name", "email"),
                )
            val diagramA = KumlDiagram(name = "A", type = DiagramType.CLASS, elements = listOf(fooFull))

            val fooStub = entityClass(id = "b1", name = "Foo", tableName = "foo", attributeNames = listOf("id"))
            val bar = entityClass(id = "b2", name = "Bar", tableName = "bar", attributeNames = listOf("id"))
            val assoc =
                UmlAssociation(
                    id = "assoc-bar-foo",
                    ends =
                        listOf(
                            UmlAssociationEnd(typeId = "b2", role = "bar"),
                            UmlAssociationEnd(typeId = "b1", role = "fooId"),
                        ),
                )
            val diagramB = KumlDiagram(name = "B", type = DiagramType.CLASS, elements = listOf(fooStub, bar, assoc))

            val merged = DomainModelMerger.merge(diagrams = listOf(diagramA, diagramB))

            val fooClasses = merged.elements.filterIsInstance<UmlClass>().filter { it.name == "Foo" }
            fooClasses shouldHaveSize 1
            fooClasses.single().id shouldBe "a1"
            fooClasses.single().attributes.map { it.name } shouldContainExactlyInAnyOrder listOf("id", "name", "email")

            val mergedAssoc = merged.elements.filterIsInstance<UmlAssociation>().single { it.id == "assoc-bar-foo" }
            mergedAssoc.ends.map { it.typeId } shouldContainExactlyInAnyOrder listOf("b2", "a1")
            mergedAssoc.ends.single { it.role == "fooId" }.typeId shouldBe "a1"
        }

        // ── Test 3: genuine attribute conflict throws ───────────────────────────────────

        test("a non-subset attribute conflict between two declarations of the same entity throws") {
            val fooA = entityClass(id = "a1", name = "Foo", tableName = "foo", attributeNames = listOf("id", "name"))
            val fooB = entityClass(id = "b1", name = "Foo", tableName = "foo", attributeNames = listOf("id", "differentAttribute"))

            val diagramA = KumlDiagram(name = "A", type = DiagramType.CLASS, elements = listOf(fooA))
            val diagramB = KumlDiagram(name = "B", type = DiagramType.CLASS, elements = listOf(fooB))

            val exception = shouldThrow<IllegalStateException> { DomainModelMerger.merge(diagrams = listOf(diagramA, diagramB)) }
            exception.message shouldContain "Foo"
            exception.message shouldContain "differentAttribute"
        }

        // ── Test 4: no duplicates -> plain union, no errors, no drops ───────────────────

        test("diagrams with entirely distinct entities merge to the plain union with no drops") {
            val foo = entityClass(id = "a1", name = "Foo", tableName = "foo", attributeNames = listOf("id"))
            val baz = entityClass(id = "b1", name = "Baz", tableName = "baz", attributeNames = listOf("id"))

            val diagramA = KumlDiagram(name = "A", type = DiagramType.CLASS, elements = listOf(foo))
            val diagramB = KumlDiagram(name = "B", type = DiagramType.CLASS, elements = listOf(baz))

            val merged = DomainModelMerger.merge(diagrams = listOf(diagramA, diagramB))

            merged.elements.filterIsInstance<UmlClass>().map { it.id } shouldContainExactlyInAnyOrder listOf("a1", "b1")
        }

        // ── Test 5 (bonus, not explicitly required but cheap coverage): association dedup ─

        test("two associations that become identical after remapping are deduplicated, but role-distinct ones are kept") {
            val fooFull = entityClass(id = "a1", name = "Foo", tableName = "foo", attributeNames = listOf("id"))
            val barA = entityClass(id = "a2", name = "Bar", tableName = "bar", attributeNames = listOf("id"))
            val diagramA =
                KumlDiagram(
                    name = "A",
                    type = DiagramType.CLASS,
                    elements =
                        listOf(
                            fooFull,
                            barA,
                            UmlAssociation(
                                id = "assoc-a",
                                ends =
                                    listOf(
                                        UmlAssociationEnd(typeId = "a2", role = "bar"),
                                        UmlAssociationEnd(typeId = "a1", role = "fooId"),
                                    ),
                            ),
                        ),
                )

            // diagramB re-declares Foo as a stub (dropped) and Bar fully (kept, distinct table), plus
            // the SAME logical association (bar -> foo, same roles) modeled independently, which
            // becomes an exact duplicate of diagramA's association once "b1" remaps to "a1" — and a
            // second, genuinely different association (different role) that must survive dedup.
            val fooStub = entityClass(id = "b1", name = "Foo", tableName = "foo", attributeNames = listOf("id"))
            val diagramB =
                KumlDiagram(
                    name = "B",
                    type = DiagramType.CLASS,
                    elements =
                        listOf(
                            fooStub,
                            UmlAssociation(
                                id = "assoc-b-duplicate",
                                ends =
                                    listOf(
                                        UmlAssociationEnd(typeId = "b1", role = "fooId"),
                                        UmlAssociationEnd(typeId = "a2", role = "bar"),
                                    ),
                            ),
                            UmlAssociation(
                                id = "assoc-b-distinct-role",
                                ends =
                                    listOf(
                                        UmlAssociationEnd(typeId = "b1", role = "reviewedFooId"),
                                        UmlAssociationEnd(typeId = "a2", role = "bar"),
                                    ),
                            ),
                        ),
                )

            val merged = DomainModelMerger.merge(diagrams = listOf(diagramA, diagramB))
            val associations = merged.elements.filterIsInstance<UmlAssociation>()

            associations shouldHaveSize 2
            associations.map { it.id } shouldContainExactlyInAnyOrder listOf("assoc-a", "assoc-b-distinct-role")
        }
    })

/** Builds a minimal `«Entity»`-stereotyped [UmlClass] for the synthetic tests. */
private fun entityClass(
    id: String,
    name: String,
    tableName: String,
    attributeNames: List<String>,
): UmlClass =
    UmlClass(
        id = id,
        name = name,
        attributes =
            attributeNames.map { attrName ->
                UmlProperty(id = "$id-$attrName", name = attrName, type = UmlTypeRef(name = "String"))
            },
        appliedStereotypes =
            listOf(
                KumlStereotypeApplication(
                    profileNamespace = ErmProfileNames.NAMESPACE,
                    stereotypeName = ErmProfileNames.ENTITY,
                    tags = mapOf(ErmProfileNames.TAG_TABLE_NAME to TagValue.StringVal(tableName)),
                ),
            ),
    )
