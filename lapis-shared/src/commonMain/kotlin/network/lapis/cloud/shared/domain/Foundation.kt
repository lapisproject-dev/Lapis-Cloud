package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/**
 * Foundation stub (see CLAUDE.md "Vorab-Befund"): V0.1.2-V0.1.4 (Mitglieder-Stammdaten,
 * Beitritts-/Austrittsworkflow, Auth/Session) do not exist yet. [MemberStatus] and
 * [AccountRole] are modelled here only as granularly as V0.1.5 (Beitraege, Dokumente,
 * Kommunikation) needs them as foreign keys / authorization checks. A real member
 * management wave replaces this stub without breaking the foreign keys defined against it.
 *
 * V0.7.2 Beitritts-/Registrierungs-Workflow delivers the actual admission/exit lifecycle this
 * stub always anticipated (see `network.lapis.cloud.shared.rpc.IRegistrationService`):
 * [APPLICATION] -> [ACTIVE] (board-approved) or [APPLICATION] -> [REJECTED] (board-rejected,
 * retained with a reason -- never silently reused as [WITHDRAWN], which means something
 * structurally different: "left after having been admitted"), and [ACTIVE] -> [WITHDRAWN]
 * (member-initiated self-service exit, no board approval needed -- "Eintritt und Austritt sind
 * ausschliesslich Willenserklaerungen der Vertragspartner"). [GUEST] is a separate, larger
 * pre-membership guest-identity concept (see the V0.6.4 Politiker-Profile guest-rating-basket
 * scope cut and the OIDC federation wave), not a target for the Austritt transition.
 *
 * This wave (V0.11.0) renamed every literal from German to English (`ANTRAG`->`APPLICATION`,
 * `AKTIV`->`ACTIVE`, `GAST`->`GUEST`, `AUSGETRETEN`->`WITHDRAWN`, `ABGELEHNT`->`REJECTED`, see
 * Flyway `V3__member_status_english_and_friend.sql`) and added [FRIEND]: a self-registerable,
 * board-approval-free, identity-unverified NON-membership account. Scope today is video
 * conferencing ONLY (see [MemberStatusSets.CONFERENCE_ELIGIBLE]) -- no Beitragspflicht, no
 * governance/accounting/LTR rights, no membership document access. Upgradeable to [APPLICATION]
 * via `IRegistrationService.applyForMembership`; see [MemberDto.friendSince].
 *
 * V1.2.11 (PdV-CSV-Import): [DONOR] and [DECEASED] are two source-CRM statuses this codebase had
 * no prior equivalent for, added to admit a one-time bulk import of the PdV's legacy membership
 * database (`MemberCsvImport`) without inventing a status this codebase's own admission workflow
 * would ever produce. Both are appended at the END of the literal list (not inserted alphabetically
 * or semantically) -- this codebase's convention for extending an already-CHECK-constrained,
 * already-serialized enum without disturbing any existing ordinal-sensitive code (see V9's own note
 * for `AuditEntityType`). Neither is in ANY [MemberStatusSets] capability set except
 * [MemberStatusSets.LOGIN_BLOCKED] -- see that set's own KDoc.
 *
 * [DONOR] = Spender/Förderer: a financial supporter, NOT a member, no Beitragspflicht. Deliberately
 * NOT the same concept as the accounting module's `external_donor` entity (§25 PartG booking-side
 * donor identity, see `10-accounting.kuml.kts`) -- this is a MEMBERSHIP STATUS on a `member` row
 * (imported from the CRM export as a bulk contact list), that is a booking entity tied to actual
 * ledger postings. The two are never linked and must not be confused.
 *
 * [DECEASED] = verstorben: a terminal, login-blocked status. Originally imported as-is from the
 * source CRM's own "verstorben" literal (V1.2.11); **since V1.2.12 it is also reachable
 * administratively** through `MemberStatusTransitions.ADMINISTRATIVELY_MANAGED` /
 * `IMemberService.updateMemberStatus` (BOARD/ADMIN, reason required), and since V1.4.4.5 that
 * transition additionally records [MemberDto.dateOfDeath]. Legally the flip is **declaratory, not
 * constitutive**: § 38 BGB ends the membership automatically with the death -- this status
 * documents that, it does not cause it. `IRegistrationService` still has no path into it. Leaving
 * it is a data correction and ADMIN-exclusive (`MemberStatusTransitions.requiresAdmin`).
 */
@Serializable
enum class MemberStatus { APPLICATION, ACTIVE, GUEST, WITHDRAWN, REJECTED, FRIEND, DONOR, DECEASED }

/**
 * V1.9.298 -- who set `member.voting_right`: [DEFAULT] = never touched (value is `true`), [MANUAL] = an administrator set it (the LupaBB sync leaves
 * it alone and only reports the difference), [LUPABB] = the LupaBB sync set it, or an administrator handed a manual value back to the sync.
 */
@Serializable
enum class VotingRightSource { DEFAULT, MANUAL, LUPABB }

@Serializable
enum class AccountRole { MEMBER, BOARD, TREASURER, ADMIN }

/**
 * The ONE place a "which statuses may do X" question is answered. Every authorization gate in
 * this codebase resolves through a named set here rather than an inline `== ACTIVE` / `!isGuest`
 * comparison, so widening a capability for a future status is a one-line edit in this object
 * plus a test, never a hunt through N call sites. Deliberately in `lapis-shared` (not server-only)
 * so a client can render the same distinction without re-deriving it.
 */
object MemberStatusSets {
    /** Full contractual membership of THIS organization (Satzung/Beitrag/Governance/LTR). */
    val ORGANIZATION_MEMBER: Set<MemberStatus> = setOf(MemberStatus.ACTIVE)

    /**
     * V1.9.388 (SEC-03) -- may read the governance data (committees, meetings, motions, votes, resolutions, protocols). Exactly
     * [ORGANIZATION_MEMBER]; friends, donors, applicants and federated guests read nothing there, whatever their role flag says.
     */
    val GOVERNANCE_READER: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * V1.9.246 "Aktionen A1" -- may see, report to, signal for and propose actions. Today exactly [ORGANIZATION_MEMBER]; this is THE extension point
     * should FRIEND or GUEST ever be allowed to take part (open question F1). Used ONLY by the activism files (`ActivismTripwireTest`).
     */
    val ACTIVISM_PARTICIPANT: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * V1.9.365 -- may publish a voluntary video bubble at an encounter table. Today exactly [ORGANIZATION_MEMBER] (ACTIVE only); guests, friends and
     * donors only watch. THE extension point should guests or friends be admitted later (change this line plus its test).
     */
    val ENCOUNTER_TABLE_CAMERA_PUBLISHER: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * V1.9.297 "Schwarzes Brett" -- may read, write, answer and boost on the bulletin board. Exactly [ORGANIZATION_MEMBER] (ACTIVE only). **Narrower
     * than [CARPOOL_PASSENGER]**, which also lets GUEST and FRIEND read the carpool offers: the board has no public or guest reading at all. Used
     * ONLY by the bulletin-board files (`NoticeBoardAccessTripwireTest`).
     */
    val NOTICE_BOARD: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * Authenticated, but NOT a member of this organization. The positive counterpart of the
     * historical `isGuest` denylist -- every "members only" gate tests [ORGANIZATION_MEMBER]
     * instead of this set directly.
     */
    val NON_MEMBER: Set<MemberStatus> = setOf(MemberStatus.GUEST, MemberStatus.FRIEND, MemberStatus.DONOR)

    /**
     * V1.9.298 -- the statuses that are guests INSIDE the video-conference, event-online and encounter-space files: consent dialog, the room's
     * `allowFederationGuests` release, the short guest token, the guest cap and the guest lobby text. This is the former meaning of [NON_MEMBER]
     * there. [MemberStatus.DONOR] is deliberately NOT in it: a donor may sign in since V1.9.298 and is treated like a member in the room (no guest
     * notice, member token lifetime, not counted against the guest cap), while every other "not a member" restriction (visibility, posting, ...)
     * still applies through [NON_MEMBER] (fail-closed). `ConferenceGuestSetTripwireTest` forbids [NON_MEMBER] in those files.
     */
    val CONFERENCE_GUEST: Set<MemberStatus> = setOf(MemberStatus.GUEST, MemberStatus.FRIEND)

    /**
     * Who must give explicit, stored consent (encounter consent text incl. recording/map paragraphs, conference guest disclaimer) before entering
     * a room: every non-member. A donor is a non-member who never signed a membership agreement, so -- although access, token lifetime and guest
     * cap treat a donor like a member ([CONFERENCE_GUEST]) -- the DSGVO proof of consent is owed exactly as for a GUEST/FRIEND.
     */
    val CONSENT_REQUIRED: Set<MemberStatus> = CONFERENCE_GUEST + MemberStatus.DONOR

    /**
     * V1.9.125 -- may ride along on a carpool offer, answer an invitation and withdraw: ACTIVE, GUEST and FRIEND. **Change of the access
     * rule** of the carpool centre (V1.9.12 made every method ORGANIZATION_MEMBER-only). Deliberately narrow: it is used ONLY by the named
     * passenger allowlist of `CarpoolService` (`CarpoolAccessTripwireTest` pins the method list and forbids every other use). Offering or
     * seeking a ride, contacting an author, inviting people and every read of other people's data stay [ORGANIZATION_MEMBER]-only.
     */
    val CARPOOL_PASSENGER: Set<MemberStatus> =
        setOf(MemberStatus.ACTIVE, MemberStatus.GUEST, MemberStatus.FRIEND, MemberStatus.DONOR)

    /**
     * V1.9.259 -- may register ITSELF for an event through the button on the public event page, and whose address on the public guest
     * form triggers the member notice mail instead of a guest registration. Anonymised and account-less rows are excluded by the query
     * (`GuestAddressAccountMatcher`), not by this set.
     */
    val EVENT_SELF_REGISTRANT: Set<MemberStatus> =
        setOf(MemberStatus.ACTIVE, MemberStatus.FRIEND, MemberStatus.GUEST, MemberStatus.DONOR)

    /** V1.9.125 -- may offer rides, invite passengers and manage participants (the V1.9.12 rule, unchanged). Only for the carpool methods. */
    val CARPOOL_DRIVER: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * V1.9.201 -- may SEE a published tender and submit or withdraw a bid on it: ACTIVE, FRIEND and GUEST. Deliberately narrow: used ONLY by the tender
     * files (`TenderAccessTripwireTest` forbids every other use). Managing a tender (BOARD/ADMIN role) stays tied to ORGANIZATION_MEMBER by the
     * role itself. Whether a GUEST can be PAID out is open and belongs to wave 3 (a guest keeps the LTR account on the home server, see
     * [LTR_ELIGIBLE]).
     */
    val TENDER_PARTICIPANT: Set<MemberStatus> =
        setOf(MemberStatus.ACTIVE, MemberStatus.FRIEND, MemberStatus.GUEST, MemberStatus.DONOR)

    /**
     * V1.9.304 "Raum-Umfragen" -- the "Mitglieder" column of a room poll: ACTIVE, which includes sponsoring members without a voting right (the
     * voting right is a separate flag, a room poll is non-binding). Exactly [ORGANIZATION_MEMBER]. Used ONLY by the room-poll files.
     */
    val ROOM_POLL_MEMBERS: Set<MemberStatus> = ORGANIZATION_MEMBER

    /** V1.9.304 -- the "Gäste und Freunde" column of a room poll. Disjoint from [ROOM_POLL_MEMBERS]; they carry no LTR weight in a room poll. */
    val ROOM_POLL_GUESTS_AND_FRIENDS: Set<MemberStatus> = setOf(MemberStatus.GUEST, MemberStatus.FRIEND, MemberStatus.DONOR)

    /** V1.9.304 -- who may answer a room poll at all (still subject to being present in the room / watching its stream). */
    val ROOM_POLL_RESPONDER: Set<MemberStatus> = ROOM_POLL_MEMBERS + ROOM_POLL_GUESTS_AND_FRIENDS

    /** May enter a conference room. THE extension point for widening FRIEND later. */
    val CONFERENCE_ELIGIBLE: Set<MemberStatus> =
        setOf(MemberStatus.ACTIVE, MemberStatus.GUEST, MemberStatus.FRIEND, MemberStatus.DONOR)

    /**
     * Darf LTR halten, empfangen und im SOZIALEN NETZ ausgeben (Beitrags-/Kommentar-Einsatz und
     * Boost) sowie das eigene LTR-Konto einsehen. Bewusst NICHT "darf LTR generell ausgeben":
     * Abstimmungs-Einsätze (`GovernanceService.castVoteBallot`), Crowdfunding-Projektgewichtung,
     * Systemisches Konsensieren, Wahlen und der Auktionsmarkt bleiben [ORGANIZATION_MEMBER]-exklusiv
     * -- siehe Vault "Meritokratisches System und Libertaler", Grundprinzip "Gäste dürfen handeln,
     * nicht ausgeben", das für das Posten gezielt und ausschliesslich dafür aufgehoben wird
     * (Vault "Soziales Netzwerk" § "FRIEND-Erweiterung -- neues Capability-Set").
     *
     * [MemberStatus.GUEST] ist bewusst NICHT enthalten, obwohl GUEST und [MemberStatus.FRIEND] sonst
     * gemeinsam [NON_MEMBER] bilden und von `SocialVisibility.readableByCondition` identisch behandelt
     * werden: eine föderierte OIDC-Gastidentität führt ihr LTR-Konto auf ihrem HEIMATSERVER, nicht
     * hier -- ein hiesiges Guthaben für sie zu führen wäre eine zweite, nicht abgleichbare
     * Kontoführung derselben Person. Ein GUEST darf im sozialen Netz also LESEN, aber nicht POSTEN.
     * Diese Asymmetrie ist gewollt und durch einen eigenen Test gepinnt.
     *
     * [MemberStatus.APPLICATION] ist ebenfalls nicht enthalten -- ein Beitrittsantragsteller darf sich
     * einloggen, um seinen Antragsstand zu sehen, aber nichts wirtschaftlich Bindendes tun (siehe den
     * "ANTRAG membership-gate audit"-Kommentar in `PeerTransferService.transferLtr`). Das gilt auch
     * für einen FRIEND, der gerade `applyForMembership` ausgelöst hat: seine Zeile steht für die Dauer
     * des Antrags auf APPLICATION, er verliert das Posting-Recht also vorübergehend, exakt wie er nach
     * [CONFERENCE_ELIGIBLE] auch den Konferenzzugang verliert (siehe [MemberDto.friendSince] KDoc).
     *
     * **Akzeptiertes Restrisiko (Welle V1.1.4, Entscheidungspunkt E-C)**: ein FRIEND-Konto ist
     * kostenlos, selbstregistriert und OHNE E-Mail-Verifikation nutzbar. `FriendRegistrationConfig
     * .requireEmailVerification` (`LAPIS_FRIEND_REQUIRE_EMAIL_VERIFICATION`, Default `false`) IST
     * ein Verifikationszwang-Schalter und wird -- seit Security-Audit-Runde 1, F1 (2026-08-19) --
     * auch von `MembershipGuards.requireLtrEligibleMembership` ausgewertet, exakt wie schon vorher
     * von `requireConferenceEligibleMembership`; siehe dessen KDoc für das gemeinsame Muster. Das
     * verbleibende Restrisiko besteht also NICHT mehr darin, dass es diesen Schalter für die
     * LTR-Fläche gar nicht gäbe, sondern einzig darin, dass er standardmäßig `false` bleibt, weil
     * kein echter SMTP-Transport existiert -- sobald ein Mailer existiert und der Schalter auf
     * `true` gestellt wird, greift die Sperre auf BEIDEN Flächen (Konferenz UND LTR/soziales Netz)
     * gemeinsam. Die einzige mengenmäßige Bremse bis dahin ist der globale Registrierungs-Deckel
     * `LAPIS_FRIEND_MAX_ACCOUNTS` (Default 500, siehe `FriendRegistrationConfig`/
     * `RegistrationService.registerFriend`) -- er begrenzt sowohl die Zahl potenzieller
     * LTR-Ausgeber als auch, in Kombination mit dem in [SocialReadPipeline]s `toDtos`-KDoc
     * dokumentierten Scraping-Vektor (Autorengewicht-Sichtbarkeit für `LTR_ELIGIBLE`-Betrachter),
     * die Zahl möglicher Abfrager.
     *
     * **Akzeptiertes Restrisiko (Welle V1.1.4, Entscheidungspunkt E-D, Security-Audit-Runde 1
     * F2, Nutzerentscheidung 2026-08-19)**: `SocialPostVisibility.PUBLIC` bleibt für
     * [MemberStatus.FRIEND] offen (siehe `SocialNetworkService.requireVisibilityAllowedFor`, die
     * nur `MEMBERS_ONLY` für [NON_MEMBER] sperrt). Damit kann ein ACTIVE-Mitglied per minimaler Peer-Transfer-
     * Überweisung (0,01 LTR, der Mindest-Einsatz, siehe `PeerTransferService`) einem identitäts-
     * ungeprüften FRIEND-Konto de facto die Fähigkeit verschaffen, auf der öffentlichen,
     * suchmaschinen-indexierten Domain zu veröffentlichen -- eine reale Autoritätsdelegation ohne
     * jede Identitätsprüfung auf der Empfängerseite. Dies ist eine bewusst akzeptierte
     * Produktentscheidung (analog zum bereits akzeptierten Scraping-Vektor oben), NICHT ein
     * Code-Fehler -- sie entsteht strukturell aus der Kombination "FRIEND darf PUBLIC posten" +
     * "jedes ACTIVE-Mitglied darf LTR an jedes LTR_ELIGIBLE-Ziel überweisen" und wäre nur durch
     * eine zusätzliche, hier bewusst nicht gezogene Einschränkung schließbar.
     */
    val LTR_ELIGIBLE: Set<MemberStatus> = setOf(MemberStatus.ACTIVE, MemberStatus.FRIEND, MemberStatus.DONOR)

    /**
     * Welle V1.9.4 "private Hintergrundbild-Uploads für Videokonferenzen". Deliberately NARROWER
     * than [CONFERENCE_ELIGIBLE] -- uploading a private background image is a STORAGE-consuming
     * write, not merely joining a call. [MemberStatus.FRIEND] is a self-registered, by-default
     * identity-UNVERIFIED account (see [LTR_ELIGIBLE] KDoc "Akzeptiertes Restrisiko") that could
     * otherwise be used as free image-hosting; [MemberStatus.GUEST] is a föderierte OIDC identity
     * whose data belongs on ITS OWN home server, not this one. Only a full [ORGANIZATION_MEMBER]
     * may upload. This gate covers UPLOAD only -- listing, viewing and deleting one's OWN already-
     * uploaded images stay available regardless of the caller's CURRENT status (see
     * `ConferenceBackgroundRoutes` KDoc), so a member who later loses ACTIVE status can still
     * remove their own photos.
     */
    val CUSTOM_BACKGROUND_UPLOAD_ELIGIBLE: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * Welle V1.9.19 "Mitglieder-Foto". Who may upload and publish a profile photo: only a full
     * [ORGANIZATION_MEMBER] ([MemberStatus.ACTIVE]) -- the same posture as
     * [CUSTOM_BACKGROUND_UPLOAD_ELIGIBLE] (storage-consuming write; FRIEND is identity-unverified,
     * GUEST's data belongs on its own home server). The public route additionally re-checks the
     * CURRENT status on every request, so a member who loses ACTIVE is never served again.
     */
    val MEMBER_PHOTO_ELIGIBLE: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * Welle V1.9.305 "Gruendungsmitglied". Who may publish the founding-member label: only an [MemberStatus.ACTIVE] member. The public
     * readers re-check the CURRENT status on every request, so the label disappears the moment a member loses ACTIVE.
     */
    val FOUNDING_MEMBER_PUBLICATION_ELIGIBLE: Set<MemberStatus> = setOf(MemberStatus.ACTIVE)

    /**
     * Welle V1.9.5 "Vorstands-Karte" (member map, second attempt). Deliberately just
     * [ORGANIZATION_MEMBER] -- narrower than e.g. [ANNIVERSARY_ELIGIBLE] or
     * [CUSTOM_BACKGROUND_UPLOAD_ELIGIBLE]'s own reasoning would suggest for a "member" concept, but
     * this is a geographic-distribution report, not a courtesy list: [MemberStatus.DONOR] never had
     * a Beitrittsvertrag with this organization, [MemberStatus.FRIEND]/[MemberStatus.GUEST] are
     * unverified/foreign-hosted identities, and [MemberStatus.APPLICATION]/[MemberStatus.WITHDRAWN]/
     * [MemberStatus.REJECTED]/[MemberStatus.DECEASED] are none of them a CURRENT resident this board
     * needs to see on a live map. Combined with `anonymized_at IS NULL` at the query site (see
     * `BoardMemberMapService`), not duplicated here.
     */
    val MEMBER_MAP_ELIGIBLE: Set<MemberStatus> = ORGANIZATION_MEMBER

    /**
     * Politician-rating basket (V0.6.4 guest basket), deliberately EXCLUDES [MemberStatus.FRIEND]
     * -- an unverified, self-registered name must not move a public trust metric.
     */
    val POLITICIAN_RATER: Set<MemberStatus> = setOf(MemberStatus.ACTIVE, MemberStatus.GUEST, MemberStatus.DONOR)

    /**
     * May not log in at all (`AuthRoutes` gate).
     *
     * V1.2.11 (PdV-CSV-Import) added [MemberStatus.DECEASED] and [MemberStatus.DONOR] here:
     * [MemberStatus.DECEASED] is terminal by definition -- a deceased person can never authenticate.
     * [MemberStatus.DONOR] was blocked as a deliberate default ("must be switched on deliberately by widening this set").
     * **V1.9.298 (owner decision) switched it on: [MemberStatus.DONOR] is no longer blocked.** For NEW data a donor account is only ever created by an
     * administrator (a legacy donor who kept an account from an earlier ACTIVE -> DONOR change can sign in again without administrator action) (`IMemberService.grantMemberAccount` or the manual Keycloak link); import, LupaBB sync, JIT provisioning and the Keycloak
     * e-mail auto-link never create or grant one ([KEYCLOAK_AUTO_LINK_BLOCKED]). A donor can never hold BOARD/TREASURER/ADMIN (legacy accounts that did are downgraded to MEMBER at startup by `DonorRoleDowngrade`).
     */
    val LOGIN_BLOCKED: Set<MemberStatus> =
        setOf(MemberStatus.WITHDRAWN, MemberStatus.REJECTED, MemberStatus.DECEASED)

    /**
     * V1.9.298 -- statuses for which the Keycloak sign-in must NOT create an implicit link by e-mail address (case 2 of `KeycloakAccountLinker`):
     * [LOGIN_BLOCKED] plus [MemberStatus.DONOR]. Without this a donor row imported or synced without an account would get access on the first
     * Keycloak login of a matching address. A donor an administrator already linked (case 1) signs in normally.
     */
    val KEYCLOAK_AUTO_LINK_BLOCKED: Set<MemberStatus> = LOGIN_BLOCKED + MemberStatus.DONOR

    /**
     * A membership that has definitively ended -- self-initiated exit ([MemberStatus.WITHDRAWN]),
     * board-rejected application ([MemberStatus.REJECTED]), or death ([MemberStatus.DECEASED]).
     * Deliberately EXCLUDES [MemberStatus.DONOR]: a donor was never an [ORGANIZATION_MEMBER] in the
     * first place (see [SepaService]'s own contribution-eligibility check, which already gates on
     * [ORGANIZATION_MEMBER] alone), so there is nothing membership-shaped to have "ended" for one.
     *
     * The one current consumer is `SepaBatchPoller.runPhaseB`'s defense-in-depth mandate revocation:
     * the actual debit-generation path is a positive allowlist ([ORGANIZATION_MEMBER]), so this set
     * is not what stops a DECEASED member from being charged -- it is what stops an ACTIVE SEPA
     * mandate and any already-GENERATED pain.008 file from being left authorizing a debit for a
     * membership that will never be charged anyway (see that function's own KDoc "Security Round 2"
     * and CLAUDE.md's V1.2.11 finding on the pre-[DECEASED] version of this list). Added here, in
     * [MemberStatusSets], instead of left as a poller-local literal, so a FUTURE terminal status
     * gets this defense-in-depth revocation for free instead of requiring every hardcoded call site
     * to be found and re-widened by hand.
     */
    val MEMBERSHIP_ENDED: Set<MemberStatus> =
        setOf(MemberStatus.WITHDRAWN, MemberStatus.REJECTED, MemberStatus.DECEASED)

    /**
     * Wem der Vorstand zum Geburtstag/Mitgliedschaftsjubiläum gratuliert (Welle V1.4.4.2). Bewusst
     * WEITER als [ORGANIZATION_MEMBER]: ein Förderer ([MemberStatus.DONOR]) ist keine
     * Vollmitgliedschaft, aber eine Person, der dieser Verein etwas verdankt -- ein Jubiläum "10
     * Jahre Förderer" ist eine berechtigte Erinnerung. [MemberStatus.FRIEND] bleibt bewusst AUSSEN:
     * eine unverifizierte Selbstregistrierung (siehe [LTR_ELIGIBLE] KDoc "Akzeptiertes Restrisiko")
     * ist keine Beziehung, der man gratuliert. [MemberStatus.GUEST]/[MemberStatus.APPLICATION]/
     * [MemberStatus.WITHDRAWN]/[MemberStatus.REJECTED]/[MemberStatus.DECEASED] ebenfalls aussen --
     * keine laufende Beziehung (bei DECEASED zusätzlich pietätlos).
     *
     * Wichtig: ein Eintrag hier sagt NICHTS über den Rechtsstatus einer Beschriftung aus -- ein
     * `ANNIVERSARY_ELIGIBLE`-Treffer mit `status == DONOR` darf nie als "N Jahre Mitgliedschaft"
     * beschriftet werden, siehe `MemberAnniversaryOverviewDto`/`AnniversaryEntryDto` KDoc
     * "Beschriftung folgt Status".
     */
    val ANNIVERSARY_ELIGIBLE: Set<MemberStatus> = setOf(MemberStatus.ACTIVE, MemberStatus.DONOR)

    /**
     * Welle V1.9.102 "Gremien, Welle B" -- the statuses a member's change TO which ends every open committee seat automatically
     * (`CommitteeSeatLifecycle`): WITHDRAWN, REJECTED, DECEASED and DONOR. A donor is not a member, so a committee seat (which presupposes
     * membership) cannot continue. DONOR is deliberately NOT part of [MEMBERSHIP_ENDED]: that set also revokes SEPA mandates
     * (`SepaBatchPoller`), and a donor keeps a running mandate. Hence this separate set, a strict superset of [MEMBERSHIP_ENDED].
     * Also used by the client to word the confirmation dialog.
     */
    val COMMITTEE_SEAT_ENDING: Set<MemberStatus> =
        setOf(MemberStatus.WITHDRAWN, MemberStatus.REJECTED, MemberStatus.DECEASED, MemberStatus.DONOR)

    /**
     * Welle V1.9.112 -- the only member status that belongs to a rule-based committee (`CommitteeMembershipMode.RULE`): an ACTIVE member.
     * Applied by the server on top of whatever the rule selects (see `CommitteeRuleGuard`), never configurable.
     */
    val RULE_COMMITTEE: Set<MemberStatus> = setOf(MemberStatus.ACTIVE)

    /** Welle V1.9.102 -- the complement of [COMMITTEE_SEAT_ENDING]: a change to one of these never ends a committee seat. */
    val COMMITTEE_SEAT_KEEPING: Set<MemberStatus> =
        setOf(MemberStatus.ACTIVE, MemberStatus.APPLICATION, MemberStatus.FRIEND, MemberStatus.GUEST)
}

/**
 * [street]/[postalCode]/[city]/[country] (V0.4.1) are a minimal, single, nullable postal address
 * -- needed by the Serienbrief/PDF engine (Beitragsrechnung/Spendenbescheinigung/Einladung all
 * mail-merge a member's postal address) and reused as-is by V0.4.2's later postal (Letterxpress)
 * dispatch. All default to `null` so existing call sites stay source-compatible. Not every member
 * has provided an address yet, and an email-only member may never need one.
 *
 * [dateOfBirth]/[nationality] (V0.5.2) are the two beneficial-owner fields a Transparenzregister
 * (§20 GwG) entry requires beyond name/residence (already covered by the address fields above) --
 * see `network.lapis.cloud.shared.domain.BeneficialOwnerDataGapDto`. Both default to `null` for the
 * same source-compatibility reason as the address fields; not every member is a board member.
 *
 * [reviewedById]/[reviewedAt]/[rejectionReason] (V0.7.2) are the board's own admission-decision
 * metadata -- set by `IRegistrationService.approveApplication`/`rejectApplication` (same shape as
 * `CrowdfundingProjectDto`'s own reviewedBy/reviewedAt/rejectionReason fields). All three stay
 * `null` for a member who was created directly (`IRegistrationService.createMemberDirect`, no
 * approval step) or who has not yet been decided ([MemberStatus.APPLICATION]).
 *
 * [friendSince] (V0.11.0) is set once, on [MemberStatus.FRIEND] self-registration, and NEVER
 * cleared afterwards -- including after `applyForMembership` flips the row to [MemberStatus
 * .APPLICATION]. Its ONE job: it tells `rejectApplication` to fall back to [MemberStatus.FRIEND]
 * rather than [MemberStatus.REJECTED] for a friend-originated application, so a declined membership
 * application does not also destroy the friend account. It does NOT keep conference access alive
 * during the pending application -- [MemberStatusSets.CONFERENCE_ELIGIBLE] checks the row's CURRENT
 * `status` only, and `status` is [MemberStatus.APPLICATION] (not in that set) for the whole time the
 * application is pending, so a friend-originated applicant temporarily loses conference access
 * exactly like any other applicant, regaining it only if/when the board approves (-> [MemberStatus
 * .ACTIVE]) or rejects back to [MemberStatus.FRIEND] via the `friendSince` fallback above. `null`
 * for every member who never went through friend self-registration.
 *
 * [dateOfDeath] (V1.4.4.5) documents § 38 BGB's automatic end of membership on death --
 * declaratory, not constitutive. DB-side only settable together with [MemberStatus.DECEASED]
 * (`chk_member_date_of_death_requires_status`). `null` means "not recorded", NOT "alive" -- the
 * field is optional (see `IMemberService.updateMemberStatus` KDoc). Deliberately NOT nulled by
 * `FoundationPersonalData.eraseMember` -- DSGVO ErwG 27 exempts the deceased from the Regulation.
 */
@Serializable
data class MemberDto(
    val id: String,
    val displayName: String,
    val email: String,
    val status: MemberStatus,
    val joinedAt: LocalDate,
    val role: AccountRole,
    val street: String? = null,
    val postalCode: String? = null,
    val city: String? = null,
    val country: String? = null,
    val dateOfBirth: LocalDate? = null,
    val nationality: String? = null,
    val reviewedById: String? = null,
    val reviewedAt: LocalDateTime? = null,
    val rejectionReason: String? = null,
    val friendSince: LocalDate? = null,
    val dateOfDeath: LocalDate? = null,
    /** Welle V1.9.13 "Gliederungsverwaltung (Landesverbände)" -- `member.regional_chapter_id`. The client resolves the chapter's name from `IRegistrationService.listRegionalChapterOptions()`. */
    val regionalChapterId: String? = null,
    /**
     * Welle V1.9.121 -- ISO 3166-1 alpha-2 code (or `XK`) chosen from the country list, `null` while only a legacy free text
     * exists. [country] stays the EFFECTIVE value (German country name when a code is set, otherwise the legacy text);
     * [countryLegacy] carries the raw legacy text only when there is no code, so the client can show "old value" without guessing.
     */
    val countryCode: String? = null,
    /** Welle V1.9.121 -- selected nationality codes (sorted; `XS` stateless / `ZZ` unclear stand alone). Empty = none chosen. */
    val nationalityCodes: List<String> = emptyList(),
    /** V151 -- `member.title` (shown before the name in letters); `null` = none. */
    val title: String? = null,
    /** Welle V1.9.121 -- raw legacy `member.country` text, only while [countryCode] is `null`. */
    val countryLegacy: String? = null,
    /** Welle V1.9.121 -- raw legacy `member.nationality` text, only while [nationalityCodes] is empty. */
    val nationalityLegacy: String? = null,
    /** V154 -- the board marked the member as a founding member (own view, "Meine Daten"). */
    val foundingMember: Boolean = false,
    /** V154 -- the founding-member label is effectively public right now (consent given, current wording, still ACTIVE). */
    val foundingMemberPublic: Boolean = false,
)

/**
 * Reduced projection of [MemberDto] for member-picker UI (committee/meeting/ledger/etc. member
 * selectors, see [network.lapis.cloud.shared.rpc.IMemberService.listMembers]). Requires an
 * authenticated caller since V1.2.11 (PdV-CSV-Import, see that method's own KDoc for why), but
 * still deliberately excludes [MemberDto.email] and [MemberDto.role] — those remain PII/
 * authorization-relevant fields no picker-shaped call needs to expose, authenticated or not.
 */
@Serializable
data class MemberSummaryDto(
    val id: String,
    val displayName: String,
)

/**
 * V1.7.2 sub-wave 2a "Keycloak als externe Benutzerverwaltung -- UI" -- one row of
 * [network.lapis.cloud.shared.rpc.IKeycloakLinkService.listUnlinkedMembers]'s admin picker: enough
 * for an ADMIN to identify the right local member ([email] is included, unlike
 * [MemberSummaryDto], specifically so an admin can match it against the Keycloak identity's own
 * email in the Keycloak admin console) without exposing the full [MemberDto] shape this
 * ADMIN-only, narrowly-scoped read has no need for.
 */
@Serializable
data class UnlinkedMemberDto(
    val memberId: String,
    val displayName: String,
    val email: String,
    /** Welle V1.9.57 -- the account role (`null`: no account). The UI shows the manual link of ANOTHER ADMIN as protected instead of offering it. */
    val role: AccountRole? = null,
)

/**
 * V1.9.35 -- address + GwG data of ONE member, returned only to BOARD/ADMIN by
 * `IMemberService.getMemberAddressForAdministration` (every successful call is audited).
 * [dateOfDeath] only feeds the client-side validation of the date of birth.
 */
@Serializable
data class MemberAddressDataDto(
    val memberId: String,
    val displayName: String,
    val street: String?,
    val postalCode: String?,
    val city: String?,
    val country: String?,
    val dateOfBirth: LocalDate?,
    val nationality: String?,
    val dateOfDeath: LocalDate?,
    /**
     * Welle V1.9.57 -- `true` when the data of an ADMIN is withheld from a BOARD caller (peer protection): every value
     * field is `null`, no error is raised. The UI shows "geschuetzt" instead of dots.
     */
    val protectedTarget: Boolean = false,
    /** Welle V1.9.121 -- see [MemberDto.countryCode]. [country] / [nationality] stay the effective values. */
    val countryCode: String? = null,
    val nationalityCodes: List<String> = emptyList(),
    val countryLegacy: String? = null,
    val nationalityLegacy: String? = null,
)
