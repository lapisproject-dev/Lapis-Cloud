package network.lapis.cloud.client

import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.routing.Routing
import kotlinx.browser.window
import network.lapis.cloud.client.encounter.renderEncounterServiceView
import network.lapis.cloud.client.encounter.renderEncounterSpaceScreen
import network.lapis.cloud.shared.auth.safeReturnTo
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatusSets

/**
 * Every top-level hash route this wave's SPA offers. Hash-based (`#/dashboard`, ...) so the Ktor
 * server never needs a SPA-fallback/catch-all route for deep links -- every request the server
 * ever sees is `/`, a static asset, an `/api/...` route, or an RPC POST path; the fragment never
 * leaves the browser. See `network.lapis.cloud.server.Application`'s `staticFiles("/", ...)`
 * registration for the same-origin serving this depends on.
 */
object Routes {
    const val LOGIN = "/login"
    const val REGISTER = "/register"

    // V0.11.0 FRIEND self-registration -- see FriendRegistrationScreen KDoc. Deliberately a
    // separate route from REGISTER, not a query-param variant of it: the two screens ask for
    // acceptance of two different legal documents (FriendTermsDisclaimer vs.
    // MembershipAgreementDisclaimer) and end on different confirmation copy.
    const val REGISTER_FRIEND = "/register-friend"
    const val DASHBOARD = "/dashboard"
    const val MEMBERS = "/members"
    const val CONTRIBUTIONS = "/contributions"
    const val DOCUMENTS = "/documents"

    /** V1.9.355: one document with its versions. */
    const val DOCUMENT_DETAIL = "/documents/:id"

    // V1.6.1 -- optional AI assistance (default OFF server-side); `requireAuth` like DOCUMENTS, the
    // server-side gates (feature switch, organization-member status, own opt-in) are the authority.
    const val STATUTE_QA = "/statute-qa"

    /**
     * V1.9.231 -- the former "Kommunikation" screen is split in two. `requireAuth` like the old route: the member tier is for everyone,
     * the board tier of [MAILING_LISTS] is gated inside the screen and (authoritatively) on the server.
     */
    const val MESSAGES = "/messages"
    const val MAILING_LISTS = "/mailing-lists"

    /** V1.9.355: administration of one mailing list. */
    const val MAILING_LIST_DETAIL = "/mailing-lists/:id"

    /** V1.9.231 -- legacy alias (bookmarks, old mails): redirects to [MESSAGES]; has no sidebar entry of its own. */
    const val COMMUNICATION = "/communication"

    // Welle V1.9.12 "Mitfahrzentrale" -- `requireAuth` wie CONTRIBUTIONS/DOCUMENTS/COMMUNICATION:
    // CarpoolService gattet serverseitig jede Methode über requireActiveMembership, kein eigenes
    // NavVisibility-Prädikat (siehe Sidebar.kt -- läuft unter showsMembershipSection).
    const val CARPOOL = "/carpool"

    // V1.9.297 "Schwarzes Brett": members only (ACTIVE) -- every method of `INoticeBoardService` gates on `MemberStatusSets.NOTICE_BOARD`, so a
    // guest or friend sees an error, not the board; the sidebar entry sits in the "Mitgliedschaft" group (visible for ACTIVE only, like the other
    // member pages). Optional `?notice=<uuid>` in the hash fragment (the deep link of the LTR statement) shows that notice above the list.
    const val NOTICE_BOARD = "/notice-board"

    // Governance UI wave: reads are open to any authenticated member (see `IGovernanceService`
    // KDoc -- no RPC method in this interface requires a role to READ), so all three routes use
    // `requireAuth`, not `requireRole`, exactly like CONTRIBUTIONS/DOCUMENTS/COMMUNICATION.
    // Privileged write actions (create committee, add member, ...) are gated inside each screen
    // instead, mirroring `DocumentsScreen`'s `canManage` posture -- see the approved plan §2/§4.
    const val COMMITTEES = "/committees"
    const val MEETINGS = "/meetings"

    /** V1.9.192 master-detail: one committee / one meeting as its own page (deep link). The id in the path is not a secret. */
    const val COMMITTEE_DETAIL = "/committees/:id"
    const val MEETING_DETAIL = "/meetings/:id"

    /**
     * V1.9.373 meeting series: the page of one series ([MEETING_SERIES_DETAIL]) and the setup page ([MEETING_SERIES_NEW], query
     * `committee=<uuid>`). No menu entry and no list of their own: they are reached from the committee page. [MEETING_SERIES] alone leads there.
     */
    const val MEETING_SERIES = "/meeting-series"
    const val MEETING_SERIES_NEW = "/meeting-series/new"
    const val MEETING_SERIES_DETAIL = "/meeting-series/:id"
    const val MOTIONS = "/motions"

    /**
     * Welle V1.9.22 "Wahlen" -- `requireAuth`, same posture as [COMMITTEES]/[MEETINGS]/[MOTIONS]: every read of `IElectionService`
     * is open to any authenticated member, the privileged actions are gated inside the screen. [ELECTION_DETAIL] and
     * [MOTION_DETAIL] carry an id in the path (`:id` via `Match.data`, like [SOCIAL_NETWORK_POST]); an election id is not a secret.
     * The voting booth never changes the URL.
     */
    const val ELECTIONS = "/elections"
    const val ELECTION_DETAIL = "/elections/:id"
    const val MOTION_DETAIL = "/motions/:id"

    /** V1.9.402 "Umlaufbeschlüsse": list and detail, same pattern as [ELECTIONS]; an answer never appears in a URL. */
    const val WRITTEN_RESOLUTIONS = "/written-resolutions"
    const val WRITTEN_RESOLUTION_DETAIL = "/written-resolutions/:id"

    /**
     * V1.9.202 "Ausschreibungen" (tenders): list and detail, `requireAuth` like [MEETINGS] -- the server decides what each status may see
     * (ACTIVE, FRIEND and GUEST read published tenders; BOARD/ADMIN manage). The id in the path is not a secret.
     */
    const val TENDERS = "/tenders"
    const val TENDER_DETAIL = "/tenders/:id"

    /**
     * V1.9.28 "Konsensieren" (systemic consensus): list and detail, same pattern as [ELECTIONS]/[ELECTION_DETAIL]. The id in the path is
     * not a secret; a rating or a receipt code never appears in a URL.
     */
    const val CONSENSUS = "/consensus"
    const val CONSENSUS_DETAIL = "/consensus/:id"

    /** V1.9.31 "Umfragen" (non-binding opinion polls): list and detail. The id in the path is not a secret; an answer never appears in a URL. */
    const val POLLS = "/polls"

    /** V1.9.246 "Aktionen A1": the list, the create form, the operator's settings, the detail page and the edit form (the longer paths are registered first). */
    const val ACTIVISM = "/activism"
    const val ACTIVISM_NEW = "/activism/new"
    const val ACTIVISM_SETTINGS = "/activism/settings"
    const val ACTIVISM_DETAIL = "/activism/:id"
    const val ACTIVISM_EDIT = "/activism/:id/edit"
    const val POLL_DETAIL = "/polls/:id"

    // Accounting UI wave: unlike Governance, every single `IAccountingService` method requires at
    // least TREASURER/BOARD/ADMIN server-side (see that interface's own class KDoc) -- there is no
    // plain-MEMBER-readable Accounting RPC at all. This route therefore gates at the route level
    // with `requireRole`, not `requireAuth` -- a deliberate deviation from the Governance UI wave's
    // routing posture, verified against every `requireRole` call site in `AccountingService.kt`.
    const val LEDGER = "/ledger"

    /** V1.9.355: one ledger account. */
    const val LEDGER_ACCOUNT_DETAIL = "/ledger/accounts/:id"

    /** V1.9.355: one journal entry. */
    const val LEDGER_JOURNAL_DETAIL = "/ledger/journal/:id"

    /** V1.9.404: the history of one fiscal year; TREASURER/ADMIN only. */
    const val LEDGER_FISCAL_YEAR_DETAIL = "/ledger/fiscal-years/:year"

    // Screen 2 of 5 -- GuV/Bilanz/Jahresabschluss, purely read-only (`getIncomeStatement`/
    // `getBalanceSheet`/`getAnnualFinancialStatement` are all `ACCOUNTING_READ_ROLES`, same
    // TREASURER/BOARD/ADMIN tier as [LEDGER]'s route guard below).
    const val FINANCIAL_REPORTS = "/financial-reports"

    // Screen 3 of 5 -- Vier-Sphären-Ergebnisrechnung + Mittelverwendungsrechnung, purely
    // read-only (`getFourSphereIncomeStatement`/`getUseOfFundsStatement` are both
    // `ACCOUNTING_READ_ROLES`, same TREASURER/BOARD/ADMIN tier as [LEDGER]/[FINANCIAL_REPORTS]).
    const val COMPLIANCE_REPORTS = "/compliance-reports"

    // V1.9.225 "Rechenschaftsbericht (PartG), R1" -- BOARD and ADMIN of a political party (SessionInfoDto.politicalParty); the server checks the
    // role first and the organisation switch second on every call. The page itself says "nicht verfügbar" for a direct link on a non-party.
    const val PARTY_REPORT = "/rechenschaftsbericht"

    /** V1.9.400: the read-only workspace of a cash auditor. No role gate here: the screen and the server check the grant itself. */
    const val CASH_AUDIT = "/cash-audit"
    const val CASH_AUDIT_JOURNAL_DETAIL = "/cash-audit/:grant/journal/:id"

    /** V1.9.400: annual collective donation receipts (TREASURER/BOARD/ADMIN). */
    const val COLLECTIVE_RECEIPTS = "/collective-receipts"

    // Screen 4 of 5 -- Kostenstellen CRUD (`createCostCenter`/`deactivateCostCenter`, both
    // `TREASURY_ROLES`) + report (`listCostCenters`/`getCostCenterReport`, both
    // `ACCOUNTING_READ_ROLES`) -- same route-level TREASURER/BOARD/ADMIN guard as [LEDGER], with
    // the narrower TREASURER/ADMIN write-gating handled inside the screen itself.
    const val COST_CENTERS = "/cost-centers"

    // Screen 5 of 5 -- external donor CRM-lite CRUD (`createExternalDonor`/`deactivateExternalDonor`,
    // both `TREASURY_ROLES`) + §25 PartG duty report (`listExternalDonors`/`getExternalDonor`/
    // `getDonationDutyReport`, all `ACCOUNTING_READ_ROLES`) -- same route-level TREASURER/BOARD/ADMIN
    // guard as [LEDGER]/[COST_CENTERS], with the narrower TREASURER/ADMIN write-gating handled
    // inside the screen itself.
    const val DONORS = "/donors"

    /** V1.9.355: one external donor. */
    const val DONOR_DETAIL = "/donors/:id"

    // Compliance UI wave, screen 1 of 5 -- GoBD-revisionssicheres Prüfprotokoll, purely read-only
    // (`IAuditLogService` has no write method at all -- see that interface's own KDoc). Role gate
    // verified against `AuditLogService.kt`'s `AUDIT_READ_ROLES` constant: TREASURER/BOARD/ADMIN,
    // the same tier as [LEDGER]/[FINANCIAL_REPORTS]/[COMPLIANCE_REPORTS]/[COST_CENTERS]/[DONORS].
    const val AUDIT_LOG = "/audit-log"

    /** V1.9.355: one audit log entry. */
    const val AUDIT_LOG_DETAIL = "/audit-log/:id"

    // Compliance UI wave, screen 2 of 5 -- full-organization export/restore + operations log.
    // Role gate verified against `BackupService.kt`/`BackupRoutes.kt`'s `requireRole` call sites:
    // ADMIN only, uniformly, for every one of `IBackupService`'s methods AND both raw HTTP routes
    // (`/api/backup/export`, `/api/backup/restore`) -- narrower than every other route in this
    // file (the first ADMIN-only route in this client).
    const val BACKUP = "/backup"

    // V1.9.134 "Vertragstexte" -- the administration of the texts shown at registration (membership agreement, FRIEND terms). Role gate verified against
    // `AgreementTextAdminService.kt`: every method `requireRole(ADMIN)`, so this route is ADMIN-only exactly like [BACKUP].
    const val AGREEMENT_TEXTS = "/agreement-texts"

    /** V1.9.196 master-detail: one agreement text as its own page (deep link); the path segment is the lower-case [network.lapis.cloud.shared.domain.AgreementTextKind] name. */
    const val AGREEMENT_TEXTS_DETAIL = "/agreement-texts/:kind"

    // Compliance UI wave, screen 3 of 5 -- AVV-Register/TOMs/DSFA/Datenpannenmeldung. Role gate
    // verified against `DsgvoComplianceService.kt`'s `COMPLIANCE_READ_ROLES` constant: BOARD/ADMIN,
    // deliberately WITHOUT TREASURER/MEMBER (unlike [AUDIT_LOG]) -- see `IDsgvoComplianceService`
    // KDoc "organizational DSGVO-compliance records, not treasury records". The narrower
    // `AVV_TOM_WRITE_ROLES` (ADMIN only) is gated inside the screen itself, not at route level.
    const val DSGVO_COMPLIANCE = "/dsgvo-compliance"

    // Compliance UI wave, screen 4 of 5 -- member-facing DSGVO rights (Auskunft/Löschung, Art.
    // 15/17/20 DSGVO) plus an ADMIN-only decide/execute queue for erasure requests + DSGVO audit
    // trail. Role gate verified against `DsgvoService.kt`'s actual call sites: `exportManifest`/
    // `requestErasure` are `requireSelfOrAdmin` (any authenticated member acting on themselves --
    // the only case this screen's self-service tier calls), while `listErasureRequests`/
    // `decideErasure`/`executeErasure`/`listAuditLog` are `requireRole(ADMIN)`. Unlike every
    // `requireRole`-gated route above, this route uses plain `requireAuth` -- the narrower ADMIN
    // tier is gated INSIDE the screen (`AppState.hasRole(ADMIN)`), mirroring [CONTRIBUTIONS]'s own
    // `requireAuth`-at-route/`canManage`-in-screen shape, because every authenticated member (not
    // just ADMIN) needs to reach this route for their own Auskunft/Löschung rights.
    const val DSGVO_RIGHTS = "/dsgvo-rights"

    // Compliance UI wave, screen 5 of 5 -- board roster + §20 GwG Transparenzregister report/
    // reminders. Role gate verified against `BoardMembershipService.kt`'s `BOARD_ADMIN_ROLES`
    // constant: BOARD/ADMIN, uniformly, for every one of `IBoardMembershipService`'s six methods --
    // no narrower write tier exists on this interface, unlike [DSGVO_COMPLIANCE], so (mirroring
    // [AUDIT_LOG]'s "route guard is the only guard" posture, just for a screen with real write
    // actions) there is no in-screen `canManage` split either.
    const val BOARD_MEMBERSHIP = "/board-membership"

    // Mail-merge/Postal-Dispatch UI wave -- read-only Letterxpress postal-dispatch audit trail
    // (design decisions D7/D8). Role gate verified against `PostalMailService.kt`'s
    // `FINANCIAL_DISPATCH_ROLES` constant (the tier `listPostalDeliveryLog` itself requires):
    // TREASURER/BOARD/ADMIN, the narrowest tier that needs to *reach* this screen at all -- the
    // narrower BOARD/ADMIN-only Einladung dispatch (`GOVERNANCE_DISPATCH_ROLES`) is gated inside
    // `MeetingsScreen.kt`'s Einladung section, not at route level.
    const val POSTAL_MAIL = "/postal-mail"

    // LTR-Wirtschaft UI wave, screen 1 of 5 -- "LTR-Konto" (own balance + ledger entries via
    // `ILtrLedgerService`; both peer-transfer forms via `IPeerTransferService`, folded onto this
    // screen because that service has no read RPC of its own -- see `LtrLedgerScreen.kt` file
    // KDoc). Role gate verified against `LtrLedgerService.kt`/`PeerTransferService.kt`: every
    // method a plain member needs to *reach* this screen at all (`getMyBalance`/`listMyEntries`/
    // `transferLtr`) only calls `resolveCurrentMember(call)`, no `requireRole` -- this route
    // therefore uses `requireAuth`, mirroring the Governance UI wave's posture (COMMITTEES/
    // MEETINGS/MOTIONS above), NOT the Accounting UI wave's route-level `requireRole`. The
    // narrower TREASURER/BOARD/ADMIN tier (`getMemberBalance`/`listMemberEntries` for a DIFFERENT
    // member, `mintLtr`, `executeArbitrationTransfer`) is gated inside the screen itself as
    // `canTreasury`, exactly like [LEDGER]/[COST_CENTERS]/[DONORS]'s in-screen `canManage` split.
    const val LTR_LEDGER = "/ltr-ledger"

    // LTR-Wirtschaft UI wave, screen 2 of 5 -- "Crowdfunding" (`ICrowdfundingService`, self-contained
    // domain: project submission, board approve/reject, member Like/Dislike, treasury monthly
    // distribution). Role gate verified against `CrowdfundingService.kt`: every method a plain
    // member needs to *reach* this screen at all (`submitProject`/`listProjects`/`getProject`/
    // `getMyReaction`/`castReaction`/`retractReaction`/`listDistributions`) only calls
    // `resolveCurrentMember(call)` (`submitProject`/`castReaction`/`retractReaction` additionally
    // gate on ACTIVE membership INSIDE the transaction, not reachable as an `AccountRole` predicate)
    // -- no `requireRole` call guards any of them. This route therefore uses `requireAuth`, same
    // posture as [LTR_LEDGER]/the Governance UI wave routes above, NOT the Accounting UI wave's
    // route-level `requireRole`. The narrower BOARD/ADMIN tier (`approveProject`/`rejectProject`)
    // and TREASURER/BOARD/ADMIN tier (`computeMonthlyDistribution`) are gated inside the screen
    // itself as `canBoard`/`canTreasury`, exactly like [LTR_LEDGER]'s in-screen `canTreasury` split.
    const val CROWDFUNDING = "/crowdfunding"

    // LTR-Wirtschaft UI wave, screen 3 of 5 -- "Auktion" (`IAuctionService`, self-contained domain:
    // englische Proxy-Bid-Auktion, Sofortkauf, plus its own ADMIN Verwaltung sub-section --
    // `auctionEnabled`/`auctionMaxValueLtr` live on `IAuctionService` itself, not
    // `IOrganizationSettingsService`, so they belong here, not on a generic settings screen). Role
    // gate verified against `AuctionService.kt`: every method a plain member needs to *reach* this
    // screen at all (`createListing`/`placeBid`/`buyNow`/`getAuction`/`listAuctions`/`listMyBids`/
    // `listMyAuctions`/`settleAuction`) only calls `resolveCurrentMember(call)`
    // (`createListing`/`placeBid`/`buyNow`/`settleAuction` additionally gate on ACTIVE membership
    // INSIDE the transaction, not reachable as an `AccountRole` predicate, same reasoning
    // [LTR_LEDGER]/[CROWDFUNDING] already document) -- no `requireRole` call guards any of them.
    // This route therefore uses `requireAuth`, same posture as [LTR_LEDGER]/[CROWDFUNDING], NOT the
    // Accounting UI wave's route-level `requireRole`. The narrower ADMIN-only tier
    // (`getAuctionComplianceDisclaimer`/`enableAuction`/`disableAuction`/`setAuctionMaxValueLtr`/
    // `getAuctionSettings`, uniformly `current.requireRole(AccountRole.ADMIN)`) is gated inside the
    // screen itself as `canAdmin`, exactly like [LTR_LEDGER]'s in-screen `canTreasury` split --
    // deliberately NOT gated by `auctionEnabled` server-side either (see `IAuctionService` KDoc "The
    // `auctionEnabled` gate"), since it is the only path an ADMIN has to switch the feature back on.
    const val AUCTION = "/auction"

    /**
     * V1.9.322 (Fiat wave c, step c2): the landing page of a partner hint link (`#/auction/hint/<64 hex>`), `requireAuth` like [AUCTION]. A visitor who is
     * not signed in has the validated id remembered (see `AuctionHintScreen.kt`) and returns here after the login. Not in the navigation.
     */
    const val AUCTION_HINT = "/auction/hint/:id"

    // LTR-Wirtschaft UI wave, screen 4 of 5 -- "Politiker" (`IPoliticianService`, self-contained
    // domain: politician profiles, member+guest Like/Dislike ranking, BOARD/ADMIN grant/revoke/
    // mandate-text administration, weight snapshots) plus a small ADMIN-only inline toggle for
    // `OrganizationSettingsDto.politicianRankingEnabled` (`IOrganizationSettingsService`). Role gate
    // verified against `PoliticianService.kt`: every method a plain member needs to *reach* this
    // screen at all (`listPoliticians`/`getPoliticianProfile`/`getTopPoliticians`/`getMyRating`/
    // `getWeightHistory`/`castRating`/`retractRating`) only calls `resolveCurrentMember(call)`
    // (`castRating`/`retractRating` additionally gate on ACTIVE-OR-GUEST membership INSIDE the
    // transaction, not reachable as an `AccountRole` predicate, same reasoning [LTR_LEDGER]/
    // [CROWDFUNDING]/[AUCTION] already document) -- no `requireRole` call guards any of them. This
    // route therefore uses `requireAuth`, same posture as [LTR_LEDGER]/[CROWDFUNDING]/[AUCTION], NOT
    // the Accounting UI wave's route-level `requireRole`. The narrower BOARD/ADMIN tier
    // (`grantPoliticianStatus`/`revokePoliticianStatus`/`updateMandateText`/`snapshotWeights`,
    // uniformly `current.requireRole(BOARD, ADMIN)`) is gated inside the screen itself as
    // `canBoard`, exactly like [LTR_LEDGER]'s in-screen `canTreasury` split. The inline
    // `politicianRankingEnabled` toggle uses a THIRD, independent RPC (`IOrganizationSettingsService`)
    // whose own role gate (TREASURER/BOARD/ADMIN read, ADMIN write) is verified separately -- see
    // `PoliticianScreen.kt`'s file KDoc "Inline ADMIN-only feature toggle".
    const val POLITICIANS = "/politicians"

    // LTR-Wirtschaft UI wave, screen 5 of 5 -- "Price-Oracle" (`IPriceOracleService`, kept as its
    // OWN screen rather than folded into [LTR_LEDGER] -- every method on this interface is
    // TREASURER/BOARD/ADMIN+, an admin/treasury operational tool, not a member-facing economy
    // screen; see `PriceOracleScreen.kt` file KDoc). Role gate verified against
    // `PriceOracleService.kt`: `getOracleConfig`/`previewCurrentPrice`/`convertDonationToLtr` all
    // call `current.requireRole(*PRICE_ORACLE_TREASURY_ROLES)` (TREASURER, BOARD, ADMIN) --
    // unlike [LTR_LEDGER]/[CROWDFUNDING]/[AUCTION]/[POLITICIANS] above, this is the Accounting UI
    // wave's route-level `requireRole` posture, NOT `requireAuth`, because there is no
    // plain-MEMBER-readable method on this interface at all -- same reasoning as [LEDGER]/
    // [FINANCIAL_REPORTS]/[COMPLIANCE_REPORTS]/[COST_CENTERS]/[DONORS]/[AUDIT_LOG]/[POSTAL_MAIL].
    // The narrower `updateOracleConfig` tier (`current.requireRole(AccountRole.ADMIN)`) is gated
    // inside the screen itself as `canManage`, exactly like [LEDGER]/[COST_CENTERS]/[DONORS]'s
    // in-screen ADMIN-only write split.
    const val PRICE_ORACLE = "/price-oracle"

    // V1.0 Videokonferenzen (Kleinsitzung), Wave 1 -- `IConferenceService` (LiveKit-backed video
    // conferencing). Role gate verified against `ConferenceService.kt`: every method a plain member
    // needs to *reach* this screen at all (`getAvailability`/`listActiveRooms`/`getRoom`/
    // `createRoom`/`joinRoom`/`leaveRoom`/`listParticipants`) only calls `resolveCurrentMember(call)`
    // + `requireActiveMembership` -- no `requireRole` call guards any of them. This route therefore
    // uses `requireAuth`, same posture as [LTR_LEDGER]/[CROWDFUNDING]/[AUCTION]/[POLITICIANS] above,
    // NOT the Accounting UI wave's route-level `requireRole`. The narrower moderator-or-BOARD/ADMIN
    // tier (`endRoom`/`removeParticipant`) is gated inside the screen itself as `canModerate`
    // (compares `AppState.session?.memberId` to `ConferenceRoomDto.createdByMemberId` OR
    // `AppState.hasRole(BOARD, ADMIN)` -- see `ConferenceScreen.kt`'s `conferenceIsModerator`),
    // exactly like those routes' own in-screen `canTreasury`/`canBoard`/`canAdmin` splits.
    //
    // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt" -- `requireAuth` alone already
    // admits a GUEST (or, since V0.11.0, a FRIEND) session (status in `NON_MEMBER`, never
    // separately checked by this route), so `joinRoom` is now
    // ACTIVE-unconditional-or-(GUEST/FRIEND + the target room's own
    // `allowFederationGuests` opt-in + a current consent acknowledgment) -- see
    // `IConferenceService` KDoc "Federated guest join". `ConferenceScreen.kt` branches this route's
    // OWN rendering on `conferenceLobbyKindOf` (`renderGuestLobby` vs. `renderLobby`), never a second route.
    const val CONFERENCE = "/conference"

    // V1.5.1 Mobile App -- additive parameterized deep link, same `:id`-via-Navigo-`Match.data`
    // shape as [SOCIAL_NETWORK_POST]. Lets `Lapis-Cloud-Mobile`'s WebView session-bridge flow
    // (see that repo's docs/webview-join-flow.adoc) land directly on a specific room instead of
    // the plain room list -- this codebase had "zero parameterized Navigo routes" for conference
    // before this (see the now-superseded note in `IConferenceService`'s "Federated guest join"
    // KDoc section, which explicitly called this a "wrong risk to add inside a trust-boundary
    // wave" at the time). Same `requireAuth` gate as [CONFERENCE] -- no new authorization
    // surface, this route only ever pre-fills which room `renderConferenceScreen`'s existing,
    // already-gated `listActiveRooms`/`joinRoom` calls act on.
    const val CONFERENCE_ROOM = "/conference/:roomId"

    /**
     * Room polls, wave B -- the page a stream viewer opens from the link or QR code of a room. It deliberately does NOT start with `/conference`
     * (that path family joins rooms) and is NOT behind [requireAuth]: an anonymous visitor sees a login prompt on the page itself and no call
     * is made. The page only reads and answers the room's poll; the server authorises every call.
     */
    const val ROOM_POLL_VIEWER = "/room-poll/:roomId"

    // V1.9.113 "Online-Teilnahme an Veranstaltungen" -- the member's way into the online conference of an EVENT. The route only names the
    // event; `IEventService.joinEventOnline` decides (window, registration, capacity) and creates the room on the first join. Same
    // `requireAuth` gate as [CONFERENCE]. A conference of an event is never part of the room list, so it has no `/conference/:roomId` link.
    const val EVENT_CONFERENCE = "/conference-event/:eventId"

    /** The path without its parameter, for building a link. */
    const val EVENT_CONFERENCE_BASE = "/conference-event"

    // V1.9.113 -- the PUBLIC page of an event's online participation (`<base>/#/event-join/<slug>`, linked from the public event page and the
    // ticket). No login: a person without an account joins here; a signed-in person is sent on to [EVENT_CONFERENCE]. Everything that
    // decides who may enter happens on the server.
    const val EVENT_JOIN = "/event-join/:slug"

    // V1.9.62 Begegnungsraum (B2) -- the list of the standing rooms and one room. German route word on purpose (design-team decision, see
    // docs/architecture/encounter-space.adoc "Client"); the Mobile bridge lands on `#/begegnung/<id>`. Same `requireAuth` gate as
    // [CONFERENCE]: who may see or enter a room is decided by `IEncounterSpaceService`, never by the route.
    const val ENCOUNTER = "/begegnung"
    const val ENCOUNTER_SPACE = "/begegnung/:spaceId"

    // V1.0 Videokonferenzen (Kleinsitzung), Wave 3 "Externes Streaming" -- `IConferenceStreamingService`
    // destination (Stream-Ziele) credential CRUD. Role gate verified against
    // `ConferenceStreamingService.kt`: `listDestinations`/`createDestination`/`updateDestination`/
    // `setDestinationEnabled`/`deleteDestination` all call `current.requireRole(AccountRole.ADMIN)` --
    // uniformly ADMIN-only, no narrower/broader tier on any of them (see
    // `IConferenceStreamingService` KDoc "Why ADMIN-only for destination CRUD but moderator-or-BOARD
    // for start/stop"). This route therefore uses the Compliance UI wave's route-level `requireRole`
    // posture ([BACKUP]'s own precedent, the first ADMIN-only route in this client), NOT [CONFERENCE]'s
    // own `requireAuth` -- deliberately a DIFFERENT, narrower gate than the moderator-facing
    // `startStream`/`pauseStream`/`resumeStream`/`stopStream`/`listStreams` tier, which stays gated
    // INSIDE `ConferenceScreen.kt` itself as `canModerate`, exactly like that screen's own
    // `endRoom`/`removeParticipant` split.
    const val CONFERENCE_STREAM_DESTINATIONS = "/conference-stream-destinations"

    /**
     * V1.9.221 -- the ADMIN page "Organisation": the settings of the whole organization in five collapsible sections (`OrganizationScreen.kt`).
     * Route-level [AccountRole.ADMIN] gate like [BACKUP]/[CONFERENCE_STREAM_DESTINATIONS]; the RPCs behind it enforce ADMIN again. Optional
     * deep link `?section=<key>`.
     */
    const val ORGANIZATION = "/organization"

    /**
     * V1.9.244 "Partnerserver P1" -- the ADMIN page behind the Organisation section "Partnerserver" (`PartnerServersScreen.kt`). No sidebar link of its
     * own. Registered BEFORE [ORGANIZATION] so the longer path is never taken for the shorter one. Route-level ADMIN gate; the RPCs enforce it again.
     */
    const val ORGANIZATION_PARTNER_SERVERS = "/organization/partner-servers"

    /**
     * V1.9.403 "Föderation" -- server relationships, Trust Anchor, signing keys. ADMIN only, reached from the "Föderation" section of
     * [ORGANIZATION]; no sidebar entry. Registered BEFORE [ORGANIZATION]. `?tab=` accepts only [FEDERATION_TAB_KEYS].
     */
    const val ORGANIZATION_FEDERATION = "/organization/federation"

    // Soziales Netzwerk, Welle V1.1.1 "Fundament & Post-Kern" -- `ISocialNetworkService`,
    // self-contained domain: Timeline lesen, Post verfassen (Inhalt + LTR-Einsatz +
    // Sichtbarkeitsstufe), eigenen Post unsichtbar machen. Role gate verified against
    // `SocialNetworkService.kt`: every method a plain member needs to *reach* this screen at all
    // (`createPost`/`listTimeline`/`getPost`/`hideOwnPost`) only calls `resolveCurrentMember(call)`
    // (`createPost` additionally gates on ACTIVE membership INSIDE the transaction, not reachable
    // as an `AccountRole` predicate, same reasoning [LTR_LEDGER]/[CROWDFUNDING]/[AUCTION]/
    // [POLITICIANS] already document) -- no `requireRole` call guards any of them. This route
    // therefore uses `requireAuth`, same posture as [LTR_LEDGER]/[CROWDFUNDING]/[AUCTION]/
    // [POLITICIANS], NOT the Accounting UI wave's route-level `requireRole`. There is no
    // in-screen role split (unlike those routes' `canTreasury`/`canBoard`/`canAdmin`) -- Welle
    // V1.1.1 has no BOARD/ADMIN/TREASURER-only surface at all yet.
    const val SOCIAL_NETWORK = "/social-network"

    /**
     * Welle V1.8.2b -- the member's own "KI-Entwürfe" screen (drafts an MCP agent created via
     * `create_post_draft`). No `/`-segment collision with any other route -- see `NavRouteMatch`'s
     * own segment-boundary matching. Resolved unconditionally in the authenticated block (no
     * `mcpEnabled`-gated route registration the way `registerMcpRoutes` gates `POST /mcp`
     * server-side) -- a direct navigation always resolves; [NavVisibility.showsAiDrafts] only ever
     * hides the SIDEBAR entry, never blocks the route itself, same posture as every other nav-gated
     * (not route-gated) screen in this file.
     */
    const val AI_DRAFTS = "/ai-drafts"

    // Soziales Netzwerk, Welle V1.1.2 "Kommentarbaum, Boosts, rekursive Gesamtgewichtung" -- deep-
    // linkable Thread-Ansicht, first parameterized route in this client (Navigo `:id` syntax, read
    // in `SocialThreadScreen.kt` via the route handler's `Match.data`, see `initRouting`'s own
    // comment on that route). Accepts EITHER a root post's id OR any descendant's id --
    // `renderSocialThreadScreen` resolves a non-root id via `getPost(id).rootId` first, exactly the
    // client-side resolution `ISocialNetworkService.getThread` KDoc "K4" prescribes for a Nicht-
    // Wurzel-ID. Same `requireAuth` gate as [SOCIAL_NETWORK] -- no separate role split, and this is
    // also the deep-link target `LtrLedgerScreen.kt`'s `SOCIAL_POST`-referenced ledger rows resolve
    // to (Review-Fund G4).
    const val SOCIAL_NETWORK_POST = "/social-network/post/:id"

    // Welle V1.1.5 "Moderation, DSA-Melde-Mechanismus, DSGVO-Content-Hard-Delete" -- BOARD/ADMIN
    // (verifiziert gegen `SocialNetworkService.kt`: `listReports`/`decideReport` sind BOARD ODER
    // ADMIN, `listContentErasures`/`decideContentErasure`/`executeContentErasure` sind ADMIN allein
    // -- die feinere ADMIN-only-Schwelle für Löschanträge wird IN-SCREEN durchgesetzt, siehe
    // `SocialModerationScreen.kt`, nicht durch eine zweite Route).
    const val SOCIAL_MODERATION = "/social-moderation"

    // V1.2.2 SEPA-Client-UI wave -- Plan §3 "Routen (Routing.kt)". Route-level guard is
    // TREASURER/BOARD/ADMIN, verified against `SepaService.kt`'s `requireSepaReadable()` call sites
    // for `listMandates`/`getMyMandate`-adjacent read paths (Plan §1 matrix) -- the SAME tier as
    // [LEDGER]/[COST_CENTERS]/[DONORS]. The narrower TREASURER/ADMIN write tier
    // (`grantMandate`-on-behalf/`revokeMandate`-of-others) is gated IN-SCREEN via
    // `SepaAuthzUi.canGrantOnBehalf`/`canTreasuryAct`, never a second route -- exactly like
    // [LEDGER]/[COST_CENTERS]/[DONORS]'s own in-screen `canManage` split.
    const val SEPA_MANDATES = "/sepa-mandates"

    // V1.2.2 SEPA-Client-UI wave -- same TREASURER/BOARD/ADMIN route-level guard as
    // [SEPA_MANDATES], verified against `requireSepaReadable()`'s tier for
    // `listBatches`/`getBatch`/`listReturns`. The narrower TREASURER/ADMIN tier
    // (`previewDebitBatch`/`createDebitBatch`/`notifyBatch`/`generateBatchFile`/
    // `markBatchSubmitted`/`cancelBatch`/`settleBatch`/`recordReturn`, all `requireSepaUsable()`)
    // is gated IN-SCREEN via `SepaAuthzUi.canTreasuryAct`/`canRecordReturn`, not a second route.
    const val SEPA_BATCHES = "/sepa-batches"

    /** V1.9.355: one SEPA run. */
    const val SEPA_BATCH_DETAIL = "/sepa-batches/:id"

    // V1.2.2 SEPA-Client-UI wave -- ADMIN-only, verified against `SepaService.kt`:
    // `getSepaComplianceDisclaimer`/`enableSepaDebit`/`disableSepaDebit`/`getSepaSettings`/
    // `getSepaCreditorSettings`/`updateSepaCreditorSettings` all call
    // `current.requireRole(AccountRole.ADMIN)`, uniformly -- same route-level ADMIN-only posture as
    // [BACKUP]/[CONFERENCE_STREAM_DESTINATIONS], the only other ADMIN-only routes in this client.
    const val SEPA_SETTINGS = "/sepa-settings"

    // Client-UI wave for GitHub Issue #5 -- TREASURER/BOARD/ADMIN route-level guard, verified
    // against `DunningService.DUNNING_READ_ROLES` (`DunningService.kt:71`), which gates
    // `listDunningCases`/`getDunningCase`. The narrower TREASURER/ADMIN write tier
    // (`DunningService.DUNNING_TREASURY_ROLES`, `issueDunningNotice`/`skipDunningLevel`/
    // `resetDunning`/`cancelDunningNotice`) is gated IN-SCREEN via `DunningAuthzUi.canTreasuryAct`,
    // not a second route -- same posture as [SEPA_MANDATES]/[SEPA_BATCHES].
    const val DUNNING_CASES = "/dunning"

    /** V1.9.355: one dunning case, id = contributionId (`/dunning-settings` has no slash, no clash). */
    const val DUNNING_CASE_DETAIL = "/dunning/:id"

    // Client-UI wave for GitHub Issue #5 -- ADMIN-only, verified against `DunningService.kt`:
    // `getDunningComplianceDisclaimer`/`enableDunning`/`disableDunning`/`createDunningLevel`/
    // `updateDunningLevel`/`deactivateDunningLevel` call `current.requireRole(AccountRole.ADMIN)`.
    // Since `f30022c`, `getDunningSettings`/`listDunningLevels` are READ_ROLES (TREASURER/BOARD/
    // ADMIN) -- but every write action this screen offers (enable/disable, level CRUD, disclaimer
    // acknowledgment) still requires ADMIN, so the route as a whole stays ADMIN-only rather than
    // reusing the [DUNNING_CASES] guard.
    const val DUNNING_SETTINGS = "/dunning-settings"

    // Welle V1.4.21 "Bedienoberfläche Offene Posten" -- TREASURER/BOARD/ADMIN auf Routenebene,
    // verifiziert gegen `OpenItemService.OPEN_ITEM_READ_ROLES`. Die engere TREASURER/ADMIN-Stufe
    // (`OPEN_ITEM_WRITE_ROLES`: anlegen, ausgleichen, verrechnen, stornieren, mahnen) wird IN-SCREEN
    // über `OpenItemAuthzUi` durchgesetzt, nie als zweite Route -- gleiche Haltung wie
    // [DUNNING_CASES]/[BANK_IMPORT]. V1.9.355: ein Posten hat seine eigene Seite [OPEN_ITEM_DETAIL]; alte
    // Links `?item=<uuid>` werden dorthin umgeleitet. In der URL steht nur die opake UUID, nie Name oder Betrag.
    const val OPEN_ITEMS = "/open-items"

    /** V1.9.355: one open item. */
    const val OPEN_ITEM_DETAIL = "/open-items/:id"

    // Welle V1.4.21 -- ADMIN-only, verifiziert gegen `ReceivableDunningService`: enable/disable und
    // die Mahnstufen-CRUD sind `requireRole(ADMIN)`. Bewusst KEIN Disclaimer-Flow (anders als
    // [DUNNING_SETTINGS]): `enableReceivableDunning()` nimmt kein Argument, siehe dessen KDoc
    // "drei Sicherungen".
    const val RECEIVABLE_DUNNING_SETTINGS = "/receivable-dunning-settings"

    // V1.2.3 Echter SMTP-Versand, Option B "Client-Deep-Links" -- the password-reset/FRIEND-email-
    // verification mails MailTemplates.kt builds now link here (`#/password-reset?token=...`,
    // `#/verify-email?token=...`), NOT a raw query on the actual page URL: the "?" lives inside the
    // hash fragment, which never leaves the browser (see this file's own KDoc "same-origin serving
    // this depends on" and [hashQueryParam]'s own KDoc) -- so the bearer-usable token never reaches
    // a server access log or a `Referer` header. Deliberately UNGUARDED (no `requireAuth`/
    // `requireRole`) -- both screens must be reachable by a logged-out visitor clicking a mail link,
    // which is the entire point.
    const val PASSWORD_RESET = "/password-reset"
    const val VERIFY_EMAIL = "/verify-email"

    // Welle V1.9.56 "E-Mail-Änderung absichern" -- the three mail links of an address change, same unguarded
    // deep-link shape as [PASSWORD_RESET]/[VERIFY_EMAIL]: [CONFIRM_EMAIL] (accept a proposal with the password),
    // [VERIFY_NEW_EMAIL] (prove the new address) and [REVOKE_EMAIL_CHANGE] (reject, from the OLD address). The
    // token is read from the hash query, removed from the URL at once and sent by POST only after a click.
    const val CONFIRM_EMAIL = "/confirm-email"
    const val VERIFY_NEW_EMAIL = "/verify-new-email"
    const val REVOKE_EMAIL_CHANGE = "/revoke-email-change"

    // Welle V1.9.57 "Admin-Peer-Schutz" -- the objection link in the mail to the TARGET of a temporary-password request. Unguarded like the
    // address-change links (the person clicking may not be signed in); the token is read from the hash query, removed from the URL at
    // once and sent by POST only after a click.
    const val PRIVILEGED_ACTION_VETO = "/privileged-action-veto"

    // Welle V1.2.8 "PSP-Checkout (Stripe)" (GitHub Issue #6) -- reachable by ANY authenticated
    // member, verified against `IPaymentGatewayService.createDonationCheckout` (no `requireRole`
    // call at all, only `resolveCurrentMember`). Same `requireAuth`-not-`requireRole` posture as
    // [CONTRIBUTIONS]/[DOCUMENTS]/[COMMUNICATION].
    const val DONATE = "/donate"

    // Welle V1.2.8 -- same `requireAuth` posture as [DONATE]: the member returns here from Stripe
    // WITH their session cookie intact (same-tab redirect, not a logged-out mail-link landing like
    // [PASSWORD_RESET]/[VERIFY_EMAIL]), so this route stays authenticated rather than open.
    // `session`/`cancelled` are read via [hashQueryParam], same pattern as `PASSWORD_RESET`'s
    // `token` -- see `StripeCheckoutClient` KDoc for why the session id lives in the hash fragment.
    const val PAYMENT_RETURN = "/payment-return"

    // Welle V1.2.8 -- TREASURER/BOARD/ADMIN route-level guard, verified against
    // `PaymentGatewayService.listPaymentTransactions`'s `TREASURY_READ_ROLES` tier -- same posture
    // as [SEPA_MANDATES]/[SEPA_BATCHES]/[DUNNING_CASES].
    const val PAYMENT_TRANSACTIONS = "/payment-transactions"

    // Welle V1.2.8 -- ADMIN-only, verified against `PaymentGatewayService.kt`:
    // `enablePaymentGateway`/`disablePaymentGateway`/`getPspConfigStatus`/`getPaymentGatewaySettings`
    // all call `current.requireRole(AccountRole.ADMIN)`, uniformly -- same posture as
    // [SEPA_SETTINGS]/[DUNNING_SETTINGS]. The ledger-account mapping fields on this same screen go
    // through the existing `IOrganizationSettingsService.updateOrganizationSettings` (also ADMIN).
    const val PAYMENT_GATEWAY_SETTINGS = "/payment-gateway-settings"

    // Welle V1.3.1 "API-Fundament, lesend" -- BOARD/ADMIN, verified against `ApiKeyService.kt`:
    // `listApiKeys`/`issueApiKey`/`revokeApiKey`/`reissueApiKey` all call
    // `current.requireRole(*API_KEY_ROLES)` where `API_KEY_ROLES = [BOARD, ADMIN]` -- same posture
    // as [MEMBERS]/[DSGVO_COMPLIANCE]/[BOARD_MEMBERSHIP]/[SOCIAL_MODERATION], the existing
    // "Verwaltung" dropdown's own tier. No new top-level dropdown -- lives inside that one.
    const val API_KEYS = "/api-keys"

    // Welle V1.4.1a "Öffentliche Website-Integration" -- ADMIN only, verified against
    // `EmbedRoutes.kt`'s `GET /api/embed/v1/admin/status` (`current.requireRole(AccountRole.ADMIN)`)
    // -- same "narrower than [BACKUP]" posture, lives in the existing ADMIN-only "System" dropdown,
    // no new top-level dropdown. Read-only screen -- see `EmbedIntegrationScreen.kt` KDoc.
    const val EMBED_INTEGRATION = "/website-integration"

    // Welle V1.4.2 "Interessenten-/Sympathisanten-CRM" -- BOARD/ADMIN, verified against
    // `CrmService.kt`: `listContacts`/`getContact`/`createContact`/`updateContact`/
    // `archiveContact`/`unarchiveContact`/`listInteractions`/`recordInteraction` all call
    // `current.requireRole(*CRM_READ_WRITE_ROLES)` where `CRM_READ_WRITE_ROLES = [BOARD, ADMIN]`;
    // `eraseContact` alone is ADMIN-only (enforced server-side, `CrmContactsScreen.kt` merely hides
    // the button for a non-ADMIN caller). Route-level gate here is `requireRole(BOARD, ADMIN)`, not
    // `requireAuth` -- there is no MEMBER-readable CRM method, same posture as [API_KEYS]. No new
    // top-level dropdown -- lives inside the existing "Verwaltung" dropdown, next to [API_KEYS].
    const val CRM = "/crm"

    // Welle V1.4.3.x "Veranstaltungen: BOARD/ADMIN-Verwaltungsoberfläche" -- BOARD/ADMIN, verified
    // against `EventService.kt`: `createEvent`/`updateEvent`/`publishEvent`/`cancelEvent`/
    // `sweepEvent` all call `current.requireRole(*EVENT_MANAGE_ROLES)` where
    // `EVENT_MANAGE_ROLES = [BOARD, ADMIN]` -- same tier as [EVENT_CHECKIN]/[CRM]. Liste +
    // Anlage/Bearbeitung/Veröffentlichen/Absagen; die nachgelagerten Screens
    // [EVENT_ROOMS]/[EVENT_VOLUNTEERS]/[CATERING]/[EVENT_CHECKIN] bleiben eigene Routen, hier nur
    // als Sekundärlinks verlinkt (kein parametrisiertes Sub-Routing in dieser Welle).
    const val EVENT_MANAGEMENT = "/events"

    // V1.9.226 "LupaBB-Abgleich" -- ADMIN only (`ILupaBbSyncService` requires the role on every call). Reached from the button "Mit LupaBB
    // abgleichen" on [MEMBERS]; no sidebar entry of its own. A sub-path of [MEMBERS], so the "Mitgliederverwaltung" link stays highlighted.
    const val MEMBER_LUPABB_SYNC = "/members/lupabb-sync"

    // V1.9.401 member import -- ADMIN only (the three server routes require the role). Reached from the button "Mitglieder importieren" on
    // [MEMBERS]; no sidebar entry of its own. A sub-path of [MEMBERS], so the "Mitgliederverwaltung" link stays highlighted.
    const val MEMBER_IMPORT = "/members/import"

    // Welle V1.9.82 "Veranstaltungs-Feed, Archiv und Import" -- BOARD/ADMIN, `IEventImportService` calls
    // `current.requireRole(BOARD, ADMIN)` first in both methods. Reached from a secondary button on [EVENT_MANAGEMENT].
    const val EVENT_IMPORT = "/events/import"

    // V1.9.204: the detail page of one event (key facts, edit form, registrations); BOARD/ADMIN like [EVENT_MANAGEMENT]. Registered AFTER
    // [EVENT_IMPORT] so the literal "/events/import" is never taken for an id.
    const val EVENT_DETAIL = "/events/:id"

    // Welle V1.9.105 "Artikel-Import" -- BOARD/ADMIN, `IArticleImportService` calls `current.requireRole(BOARD, ADMIN)` first in both
    // methods. Reached from a secondary button on [ARTICLES].
    const val ARTICLE_IMPORT = "/articles/import"

    // Welle V1.4.3.2 "Veranstaltungen: Ticketing/QR-Codes" -- BOARD/ADMIN, verified against
    // `EventService.kt`: `openCheckIn`/`checkInByCode`/`checkInRegistration`/`reissueTicket` all
    // call `current.requireRole(*EVENT_MANAGE_ROLES)` where `EVENT_MANAGE_ROLES = [BOARD, ADMIN]` --
    // same tier as [CRM]/[API_KEYS]. [EVENT_CHECKIN] lists upcoming events to check in for;
    // [EVENT_CHECKIN_EVENT] is the door itself, parameterized like [SOCIAL_NETWORK_POST].
    const val EVENT_CHECKIN = "/event-checkin"
    const val EVENT_CHECKIN_EVENT = "/event-checkin/:id"

    // Welle V1.4.3.4 "Raumverwaltung für Veranstaltungen" -- BOARD/ADMIN, verified against
    // `EventRoomService.kt`: every `IEventRoomService` method calls
    // `current.requireRole(*EVENT_ROOM_MANAGE_ROLES)` where `EVENT_ROOM_MANAGE_ROLES = [BOARD, ADMIN]`
    // -- same tier as [EVENT_CHECKIN]/[CRM]. Room master-data CRUD only; assigning a room to an
    // event happens on `EventsScreen.kt`'s own create/edit form (see that screen's own comment),
    // not here.
    const val EVENT_ROOMS = "/event-rooms"

    // Welle V1.4.3.5 "Catering-Management für Veranstaltungen" -- BOARD/ADMIN, verified against
    // `CateringService.kt`: every `ICateringService` method calls
    // `current.requireRole(*CATERING_MANAGE_ROLES)` where `CATERING_MANAGE_ROLES = [BOARD, ADMIN]`
    // -- same tier as [EVENT_ROOMS]/[CRM]. Aggregierte Bestellpositions-CRUD nur; siehe
    // `CateringOrderInput` KDoc für die Art.-9-DSGVO-Begründung, warum dies aggregiert bleibt.
    const val CATERING = "/catering"

    // Welle V1.4.3.7 "Helfer-/Schichtplanung für Veranstaltungen" -- BOARD/ADMIN für die
    // Schicht-VERWALTUNG, verified against `EventVolunteerService.kt`: `createShift`/`updateShift`/
    // `cancelShift`/`getShiftRoster` all call `current.requireRole(*EVENT_VOLUNTEER_MANAGE_ROLES)`
    // where `EVENT_VOLUNTEER_MANAGE_ROLES = [BOARD, ADMIN]` -- same tier as [EVENT_ROOMS]/
    // [CATERING]. Die Selbstbedienungs-Route [MY_VOLUNTEER_SHIFTS] ist bewusst getrennt
    // (`requireAuth`, siehe deren eigenen KDoc-Kommentar unten) -- `listShifts`/`signUpSelf`/
    // `cancelOwnSignup` verlangen KEINE Rolle, nur `resolveCurrentMember`.
    const val EVENT_VOLUNTEERS = "/event-volunteers"

    // Welle V1.4.3.7 -- `requireAuth`, NICHT `requireRole`: jedes authentifizierte Mitglied kann
    // sich selbst für eine Schicht an-/abmelden (Selbstbedienung, mirrors [IEventService
    // .registerSelf]/[.cancelOwnRegistration]) -- gleiche Haltung wie [MEMBER_FINANCES]/
    // [TRAVEL_EXPENSES], nicht die BOARD/ADMIN-Schicht-VERWALTUNG unter [EVENT_VOLUNTEERS].
    const val MY_VOLUNTEER_SHIFTS = "/my-volunteer-shifts"

    // Welle V1.9.33 -- `requireAuth`: jedes Mitglied sieht die kommenden Veranstaltungen und meldet sich selbst an/ab
    // ([renderMemberEventsScreen], `IEventService.registerSelf`/`cancelOwnRegistration`); die Verwaltung ist [EVENT_MANAGEMENT].
    const val MY_EVENTS = "/my-events"

    // Welle V1.4.4.1 "Beitragshistorie" -- `requireAuth`, NICHT `requireRole`: jedes authentifizierte
    // Mitglied erreicht diese Route für die EIGENE Historie (Selbstauskunft), die engere
    // TREASURER/BOARD/ADMIN-Schwelle für eine FREMDE Mitglieds-Id wird ausschließlich serverseitig in
    // `MemberFinancialHistoryService` durchgesetzt (ForbiddenException) -- gleiche Haltung wie
    // [DSGVO_RIGHTS]/[CONTRIBUTIONS], nicht die Accounting-Welle mit Route-Level-`requireRole`.
    // Optionaler Query-Parameter `?member=<uuid>` im Hash-Fragment (Muster [PAYMENT_RETURN]); ohne
    // Parameter = eigene Historie.
    const val MEMBER_FINANCES = "/member-finances"

    // Welle V1.4.4.2 "Geburtstage & Jubiläen" -- BOARD/ADMIN, verified against
    // `MemberAnniversaryService.kt`: `getUpcomingAnniversaries` calls
    // `current.requireRole(*ANNIVERSARY_READ_ROLES)` (BOARD, ADMIN) -- same tier as [CRM]/
    // [EVENT_CHECKIN], route-level `requireRole`, NOT `requireAuth` -- anders als [MEMBER_FINANCES]
    // gibt es hier bewusst KEINE Selbstauskunft-Variante (Design-Review: kein fachlicher Grund, einem
    // Mitglied die gesammelte Geburtstagsliste aller anderen zu zeigen). Lebt in der bestehenden
    // "Verwaltung"-Dropdown, direkt neben [EVENT_CHECKIN].
    const val MEMBER_ANNIVERSARIES = "/anniversaries"

    // Welle V1.4.4.3 "Mitgliederlebenszyklus: Ehrungsverwaltung" -- BOARD/ADMIN, verified against
    // `MemberHonorService.kt`: every method calls `current.requireRole(*HONOR_READ_WRITE_ROLES)`
    // (BOARD, ADMIN), `deleteHonor` alone narrows to ADMIN -- same tier as [MEMBER_ANNIVERSARIES],
    // route-level `requireRole`, NOT `requireAuth` -- es gibt bewusst KEINE Selbstauskunft-Variante
    // (gleiche Design-Entscheidung wie bei [MEMBER_ANNIVERSARIES], kein fachlicher Grund, einem
    // Mitglied die gesammelte Ehrungsliste aller anderen zu zeigen). Optionaler Query-Parameter
    // `?member=<uuid>` im Hash-Fragment (Muster [MEMBER_FINANCES]) filtert auf ein einzelnes
    // Mitglied; ohne Parameter = board-weite Liste. Lebt in der bestehenden "Verwaltung"-Dropdown,
    // direkt neben [MEMBER_ANNIVERSARIES].
    const val MEMBER_HONORS = "/honors"

    // Welle V1.4.4.4 "Mitgliederlebenszyklus: Familienmitgliedschaften" -- BOARD/ADMIN, verified
    // against `MemberFamilyService.kt`: every method calls `current.requireRole(*FAMILY_ROLES)`
    // (BOARD, ADMIN), `deleteFamily` alone narrows to ADMIN -- same tier as [MEMBER_HONORS],
    // route-level `requireRole`, NOT `requireAuth`; bewusst KEINE Selbstauskunft-Variante. Optionaler
    // Query-Parameter `?family=<uuid>` (Muster [MEMBER_HONORS]/[MEMBER_FINANCES]) öffnet eine Familie
    // direkt. Lebt in der bestehenden "Verwaltung"-Dropdown, direkt neben [MEMBER_HONORS].
    const val MEMBER_FAMILIES = "/families"

    // Welle V1.9.6 "Vorstands-Karte, Client-Hälfte" -- BOARD/ADMIN, verifiziert gegen
    // BoardMemberMapService.kt: current.requireRole(BOARD, ADMIN) -- keine Selbstauskunft-Variante
    // (dieselbe Design-Entscheidung wie MEMBER_ANNIVERSARIES). Lebt in der Verwaltung-Dropdown,
    // direkt neben "Geburtstage & Jubiläen". Kein Query-Parameter -- bewusst kein Deep-Link auf eine
    // einzelne PLZ (Security-Checkliste, docs/architecture/member-map.adoc).
    const val MEMBER_MAP = "/member-map"

    // Welle V1.9.59 "Mitgliederzahlen ueber Zeit" -- BOARD/ADMIN, verifiziert gegen MemberStatisticsService.kt:
    // requireRole(BOARD, ADMIN) als erste Anweisung -- keine Selbstauskunft-Variante, nur Zaehler je Zeitraum.
    // Lebt in der Verwaltung-Dropdown, direkt nach der Mitgliederkarte. Kein Query-Parameter.
    const val MEMBER_STATISTICS = "/member-statistics"

    // Welle V1.9.81 "E-Mail-Stundenbudget" -- ADMIN only, verifiziert gegen MailDeliveryStatusService.kt: requireRole(ADMIN) als erste
    // Anweisung. Lebt in der System-Gruppe. Nur Zaehler und die geschlossenen Zweck-Namen, keine Adressen; kein Query-Parameter.
    const val MAIL_DELIVERY = "/mail-delivery"

    // Welle V1.4.5.1.1 "Kontoauszuege" -- TREASURER/BOARD/ADMIN auf Routenebene, verifiziert gegen
    // `BankStatementService.kt`s `BANK_STATEMENT_READ_ROLES`. Die engere TREASURER/ADMIN-Stufe
    // (`BANK_STATEMENT_WRITE_ROLES` = `BankStatementRoutes.BANK_STATEMENT_UPLOAD_ROLES`) wird
    // IN-SCREEN ueber `BankStatementAuthzUi.canWrite` durchgesetzt, nie als zweite Route -- gleiche
    // Haltung wie [SEPA_MANDATES]/[DUNNING_CASES]/[LEDGER]. V1.9.355: ein Import hat seine eigene Seite
    // [BANK_IMPORT_DETAIL]; alte Links `?import=<uuid>` werden dorthin umgeleitet.
    const val BANK_IMPORT = "/bank-import"

    /** V1.9.355: one bank statement import with its lines. */
    const val BANK_IMPORT_DETAIL = "/bank-import/:importId"

    /** V1.9.355: one line of an import. */
    const val BANK_IMPORT_LINE = "/bank-import/:importId/lines/:lineId"

    /**
     * Welle V1.4.14 "Mehrere Bankkonten" + Wave 2 "FinTS/HBCI-Live-Kontoabruf" -- TREASURER/BOARD/
     * ADMIN on the route level, verified against `BankAccountService.kt`'s `BANK_ACCOUNT_READ_ROLES`
     * (identical tier to [BANK_IMPORT]). The narrower ADMIN-only tier for the five FinTS setup/
     * reauth/disable methods (`BANK_ACCOUNT_FINTS`-equivalent, see `IBankAccountService.kt` KDoc) is
     * enforced IN-SCREEN via `BankAccountAuthzUi.canManageFinTs`, never as a second route -- same
     * posture [BANK_IMPORT]/[SEPA_MANDATES]/[DUNNING_CASES] already establish for their own
     * narrower in-screen gates.
     */
    const val BANK_ACCOUNTS = "/bank-accounts"

    // Welle V1.4.10.1 "Beitragsvergünstigungen: Bedienoberfläche" -- BOARD/ADMIN auf Routenebene,
    // verifiziert gegen `ContributionReliefService.kt`s `RELIEF_DECISION_ROLES = [BOARD, ADMIN]`,
    // die `listReliefRequests`/`decideReliefRequest`/`retryReliefExecution` gleichermaßen gatet.
    // **Abweichend von fast jeder anderen FINANCE-Route** ([LEDGER]/[SEPA_MANDATES]/
    // [DUNNING_CASES]/[PAYMENT_TRANSACTIONS]/[BANK_IMPORT], alle TREASURER/BOARD/ADMIN) -- ein
    // TREASURER genehmigt/lehnt hier NICHT ab (Stolperfalle laut Plan: ein Copy-Paste von einer
    // benachbarten FINANCE-Route würde das falsche, zu weite Gate übernehmen). Die
    // Selbstbedienungsseite (Stundung beantragen, Beitragsvergünstigung beantragen, eigene
    // Anträge zurückziehen) braucht KEINE eigene Route -- sie lebt als neuer Abschnitt direkt in
    // [CONTRIBUTIONS] (`requireAuth`, jedes authentifizierte Mitglied), siehe
    // `ContributionsScreen.kt`.
    const val CONTRIBUTION_RELIEF = "/contribution-relief"

    /**
     * Welle V1.9.18 "Verwaltung der Mitgliedschaftsstufen" -- TREASURER/ADMIN on the route level, verified
     * against `ContributionService.kt`'s `TREASURY_ROLES`, which `createMembershipTier`/`updateMembershipTier`/
     * `listMembershipTierOverview`/`generateContributionsForPeriod` all gate on. **Narrower than its FINANCE
     * neighbours** ([LEDGER]/[SEPA_MANDATES]/[DUNNING_CASES]/[PAYMENT_TRANSACTIONS]/[BANK_IMPORT] admit BOARD
     * too) -- BOARD neither maintains tiers nor may see the per-tier member counts; a copy-paste from a
     * neighbouring route would take over the wrong, too wide gate (same trap as [CONTRIBUTION_RELIEF], just in
     * the other direction).
     */
    const val MEMBERSHIP_TIERS = "/membership-tiers"

    /**
     * Welle V1.4.11 "Reisekostenabrechnung für Vorstand und Funktionsträger" -- Selbstbedienung,
     * `requireAuth` (jedes authentifizierte Mitglied). "Vorstand und Funktionsträger" ist der
     * reale Nutzungsfall, KEINE technische Schranke -- jedes Mitglied kann für sich selbst einen
     * Antrag stellen. Optionaler Query-Parameter `?report=<uuid>` (Muster [MEMBER_HONORS]) hebt
     * einen Antrag in der eigenen Liste hervor.
     */
    const val TRAVEL_EXPENSES = "/travel-expenses"

    /**
     * Welle V1.4.11 -- Freigabe-Warteschlange. BOARD/ADMIN, **NICHT TREASURER** -- verifiziert
     * gegen `TravelExpenseService.kt`s `TRAVEL_EXPENSE_DECISION_ROLES = [BOARD, ADMIN]`, die
     * `listReports`/`decideReport`/`retryPosting` gleichermaßen gatet. Abweichend von fast jeder
     * anderen FINANCE-Route ([LEDGER]/[SEPA_MANDATES]/[DUNNING_CASES]/[PAYMENT_TRANSACTIONS]/
     * [BANK_IMPORT], alle TREASURER/BOARD/ADMIN) -- ein Copy-Paste von einer Nachbarroute würde
     * das falsche, zu weite Gate übernehmen, siehe [CONTRIBUTION_RELIEF] KDoc für den gleichen
     * Stolperstein.
     */
    const val TRAVEL_EXPENSE_APPROVALS = "/travel-expense-approvals"

    /**
     * Welle V1.9.122 -- the travel expense settings (tiers, meal percentages, mileage/passenger rate, the contact person for
     * questions, optional account mappings). **ADMIN only**, same as the writer `ITravelExpenseService.updateTravelExpenseSettings`
     * and the neighbouring configuration screens ([SEPA_SETTINGS], [DUNNING_SETTINGS]).
     */
    const val TRAVEL_EXPENSE_SETTINGS = "/travel-expense-settings"

    /**
     * Welle V1.4.12 "Übungsleiter- und Ehrenamtspauschale" -- Selbstbedienung, `requireAuth`
     * (jedes authentifizierte Mitglied), gleiche Grammatik wie [TRAVEL_EXPENSES]. Optionaler
     * Query-Parameter `?payment=<uuid>`.
     */
    const val VOLUNTEER_ALLOWANCES = "/volunteer-allowances"

    /**
     * Welle V1.4.12 -- Freigabe-Warteschlange. BOARD/ADMIN, **NICHT TREASURER** -- verifiziert
     * gegen `VolunteerAllowanceService.kt`s `VOLUNTEER_ALLOWANCE_DECISION_ROLES = [BOARD, ADMIN]`,
     * gleicher Copy-Paste-Stolperstein wie [CONTRIBUTION_RELIEF]/[TRAVEL_EXPENSE_APPROVALS].
     */
    const val VOLUNTEER_ALLOWANCE_APPROVALS = "/volunteer-allowance-approvals"

    /**
     * Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- `requireAuth` (jedes
     * authentifizierte ORGANIZATION_MEMBER), gleiche Grammatik wie [TRAVEL_EXPENSES]. Der Editor
     * ist ein Zustand INNERHALB dieses Bildschirms (keine eigene Route) -- BOARD/ADMIN sehen
     * zusätzliche Reiter "Freigabe"/"Veröffentlicht" auf derselben Route, gesteuert über die
     * Rolle des angemeldeten Mitglieds, nicht über einen zweiten Pfad.
     */
    const val ARTICLES = "/articles"

    /**
     * Welle V1.9.14 "Gliederungsverwaltung (Landesverbände), Oberfläche" -- ADMIN-only, verified
     * against `RegionalChapterService.kt`: `listChapters`/`createChapter`/`renameChapter`/
     * `deleteChapter`/`listOfficers`/`grantOfficer`/`revokeOfficer` all call
     * `current.requireRole(AccountRole.ADMIN)`, uniformly -- same route-level ADMIN-only posture as
     * [BACKUP]/[SEPA_SETTINGS]/[CONFERENCE_STREAM_DESTINATIONS]. Lives in the existing ADMIN-only
     * "Verwaltung" dropdown, directly next to [MEMBERS] -- no new top-level dropdown.
     */
    const val REGIONAL_CHAPTERS = "/regional-chapters"

    /**
     * Welle V1.9.14 -- the "Landesvorstand" (regional-chapter officer) self-service roster. NOT
     * `requireRole`-gated at all: reachability depends only on the session's server-computed
     * `SessionInfoDto.chapterScope` (see [NavVisibility.showsChapterRoster]) -- a caller without an
     * active officer grant is redirected to [DASHBOARD] without a toast, mirroring
     * `renderChapterRosterScreen`'s own `NoLongerOfficer` state for a grant that lapses AFTER the
     * route already resolved.
     */
    const val MY_CHAPTER = "/my-chapter"

    /**
     * V1.9.145 -- the member finder of a member (consent, requests, connections). `requireAuth` only: the screen itself checks the status
     * (ACTIVE) before it calls the server, because the server refuses every other status with a plain "forbidden" and a request of the hourly budget.
     */
    const val MEMBER_FINDER = "/member-finder"
}

private var appRouting: Routing? = null

/** V1.9.187: the outlet and the render function of the route shown last, for [rerenderCurrentRoute]. */
private var lastPageContainer: SimplePanel? = null
private var lastRender: ((SimplePanel) -> Unit)? = null

/**
 * V1.9.187 -- draws the CURRENT route again into the same outlet ("Einführungen wieder aufklappen" in the help menu). Navigo does not
 * resolve an unchanged URL a second time, so this calls the render function of the last `show` directly. It does not touch the focus
 * request, the live region or the document title (it is a redraw, not a route change). Does nothing before the first route was shown.
 */
internal fun rerenderCurrentRoute() {
    val container = lastPageContainer ?: return
    val render = lastRender ?: return
    container.removeAll()
    try {
        render(container)
    } catch (e: Throwable) {
        kotlin.js.console.error("Screen render failed: ${e.message}", e)
        notifyError(tr("Diese Seite konnte nicht geladen werden -- bitte laden Sie die Seite neu."))
    }
}

/** The routes between which the master-detail list focus survives: all master-detail families (V1.9.192, extended in V1.9.193 and V1.9.355). */
private val MASTER_DETAIL_ROUTES =
    setOf(
        Routes.COMMITTEES,
        Routes.COMMITTEE_DETAIL,
        Routes.MEETINGS,
        Routes.MEETING_DETAIL,
        Routes.MEETING_SERIES_DETAIL,
        Routes.MOTIONS,
        Routes.MOTION_DETAIL,
        Routes.AGREEMENT_TEXTS,
        Routes.AGREEMENT_TEXTS_DETAIL,
        Routes.TENDERS,
        Routes.TENDER_DETAIL,
        Routes.EVENT_MANAGEMENT,
        Routes.EVENT_DETAIL,
        Routes.SEPA_BATCHES,
        Routes.SEPA_BATCH_DETAIL,
        Routes.DUNNING_CASES,
        Routes.DUNNING_CASE_DETAIL,
        Routes.OPEN_ITEMS,
        Routes.OPEN_ITEM_DETAIL,
        Routes.DONORS,
        Routes.DONOR_DETAIL,
        Routes.LEDGER,
        Routes.LEDGER_ACCOUNT_DETAIL,
        Routes.LEDGER_JOURNAL_DETAIL,
        Routes.LEDGER_FISCAL_YEAR_DETAIL,
        Routes.AUDIT_LOG,
        Routes.AUDIT_LOG_DETAIL,
        Routes.DOCUMENTS,
        Routes.DOCUMENT_DETAIL,
        Routes.BANK_IMPORT,
        Routes.BANK_IMPORT_DETAIL,
        Routes.BANK_IMPORT_LINE,
        Routes.MAILING_LISTS,
        Routes.MAILING_LIST_DETAIL,
        Routes.CASH_AUDIT,
        Routes.CASH_AUDIT_JOURNAL_DETAIL,
    )

/** V1.9.355: words that are never a record id of a master-detail route. */
internal val RESERVED_RECORD_IDS = setOf("new", "import")

/** Programmatic navigation (nav tiles, post-login/-logout redirects, guards) -- see [initRouting]. */
fun navigateTo(route: String) {
    appRouting?.navigate(route)
}

/**
 * Registers every route in [Routes], wires the auth/role guards described in the V0.7.3 plan
 * ("Routing/navigation structure"), and resolves whatever hash is already in the URL. Must be
 * called exactly once, from `App.start()`, AFTER the initial `getSessionInfo()` boot-time probe
 * has populated (or failed to populate) [AppState.session] -- otherwise the very first resolve
 * would see a stale, always-unauthenticated state and bounce a genuinely logged-in visitor
 * (refreshing the page) to `/login` before their session had a chance to load.
 *
 * [pageContainer] is the ROUTE OUTLET (V1.9.70: not the whole `.lapis-content` landmark -- the permanent conference dock host sits next to it
 * and is never cleared by routing, so a running conference survives a route change). It is cleared and re-populated by every route handler -- each screen owns its own
 * `renderXScreen(container)` top-level function in its own file (`LoginScreen.kt`,
 * `DashboardScreen.kt`, ...).
 */
fun initRouting(pageContainer: SimplePanel) {
    val routing = Routing.init(useHash = true)
    appRouting = routing

    /**
     * Round-2-review fix (2026-07-23): wraps every screen render in a `try`/`catch`. Before this
     * fix, an exception thrown anywhere inside a `renderXScreen(container)` call unwound silently
     * -- swallowed by Navigo's own promise-based route-resolution queue (`src/Q.ts`), which never
     * surfaces a rejected/thrown handler to the browser console -- leaving the user looking at a
     * half-rendered or entirely frozen screen with zero diagnostic trail. This is exactly how the
     * `addCssClass("btn btn-outline-primary text-start")`-shaped bug (multi-class string passed to
     * a function that only ever adds a single literal token -- see `CssClasses.kt`) went unnoticed:
     * `DashboardScreen`'s body silently stopped rendering after the first broken `navTile()` call,
     * and -- because the same exception aborted `callHandler` before Navigo's post-handler
     * `updatePageLinks()` re-scan could run -- the top navbar's links never got hooked into
     * Navigo's click-hijacking either, so they looked broken too even though their own markup was
     * fine. A real render exception now at least reaches the console and a user-facing toast
     * instead of vanishing.
     */
    fun show(
        route: String,
        render: (SimplePanel) -> Unit,
    ) {
        NavHighlight.setActiveRoute(route)
        // V1.9.192: the remembered list focus lives only while the person stays inside a master-detail family.
        if (route !in MASTER_DETAIL_ROUTES) MasterDetailFocus.clearAll()
        // Welle V1.4.31: a ROUTE CHANGE lets the next page header take the focus -- not the first route shown (M7, see `PageFocus`).
        PageFocus.onRouteShown()
        // Welle V1.9.34: the unread-message pill in the navbar refreshes on each route change (event-driven, no timer).
        UnreadMessages.onRouteShown()
        lastPageContainer = pageContainer
        lastRender = render
        pageContainer.removeAll()
        try {
            render(pageContainer)
        } catch (e: Throwable) {
            kotlin.js.console.error("Screen render failed: ${e.message}", e)
            notifyError(tr("Diese Seite konnte nicht geladen werden -- bitte laden Sie die Seite neu."))
        }
    }

    /**
     * V1.9.355: shows the detail page of one record. A blank id, or a literal sub-route word that could be added next to the list later
     * ([RESERVED_RECORD_IDS], same protection as `/events/import`), goes back to the list.
     */
    fun showRecord(
        route: String,
        listRoute: String,
        id: String?,
        render: (SimplePanel, String) -> Unit,
    ) {
        if (id.isNullOrBlank() || id in RESERVED_RECORD_IDS) {
            routing.navigate(listRoute)
        } else {
            show(route) { container -> render(container, id) }
        }
    }

    routing.kvOn(Routes.LOGIN) {
        if (AppState.isAuthenticated) {
            // V1.9.89: an already signed-in caller who followed an OAuth authorize link goes on to the consent page.
            // V1.9.397: or on to the page they wanted before the login.
            continueAfterLogin(
                currentMemberId = AppState.session?.memberId,
                dashboard = { routing.navigate(Routes.DASHBOARD) },
                navigate = { routing.navigate(it) },
            )
        } else {
            show(Routes.LOGIN, ::renderLoginScreen)
        }
    }
    routing.kvOn(Routes.REGISTER) {
        if (AppState.isAuthenticated) {
            routing.navigate(Routes.DASHBOARD)
        } else {
            show(Routes.REGISTER, ::renderRegistrationScreen)
        }
    }
    routing.kvOn(Routes.REGISTER_FRIEND) {
        if (AppState.isAuthenticated) {
            routing.navigate(Routes.DASHBOARD)
        } else {
            show(Routes.REGISTER_FRIEND, ::renderFriendRegistrationScreen)
        }
    }
    routing.kvOn(Routes.DASHBOARD) {
        requireAuth(routing) { show(Routes.DASHBOARD, ::renderDashboardScreen) }
    }
    routing.kvOn(Routes.MEMBERS) {
        // Welle V1.4.4.4 review fix (MAJOR finding): TREASURER added alongside BOARD/ADMIN so a
        // Schatzmeister can reach the roster's "Mitgliedschaftsstufe" section (assign a real tier --
        // `MemberService.updateMemberMembershipTier` already requires TREASURER/ADMIN for that
        // action). `renderMemberAdministrationScreen` itself hides the two BOARD/ADMIN-exclusive
        // sections (pending applications, direct member creation) from a TREASURER caller -- see
        // that function's class KDoc.
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            // `?member=<id>` (e.g. "Mitglied öffnen" in the LupaBB comparison): read HERE and handed over (pattern OPEN_ITEMS)
            show(Routes.MEMBERS) { container -> renderMemberAdministrationScreen(container, hashQueryParam("member")) }
        }
    }
    routing.kvOn(Routes.REGIONAL_CHAPTERS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) { show(Routes.REGIONAL_CHAPTERS, ::renderRegionalChaptersScreen) }
    }
    routing.kvOn(Routes.MY_CHAPTER) {
        // No toast/redirect-with-message: a caller without an active officer grant simply never sees
        // this route offered (NavVisibility.showsChapterRoster), so silently sending them to the
        // dashboard mirrors every other nav-gated-not-route-gated route's "route resolves, screen
        // decides" posture -- see Routes.AI_DRAFTS KDoc for the same reasoning.
        requireAuth(routing) {
            if (NavVisibility.showsChapterRoster(AppState.session?.chapterScope)) {
                show(Routes.MY_CHAPTER, ::renderChapterRosterScreen)
            } else {
                routing.navigate(Routes.DASHBOARD)
            }
        }
    }
    routing.kvOn(Routes.CONTRIBUTIONS) {
        requireAuth(routing) { show(Routes.CONTRIBUTIONS, ::renderContributionsScreen) }
    }
    routing.kvOn(Routes.DOCUMENTS) { params ->
        val hash = routeHashOfMatch(Routes.DOCUMENTS, params.asDynamic().queryString as? String)
        requireAuth(routing) { show(Routes.DOCUMENTS) { container -> renderDocumentsScreen(container, hash) } }
    }
    routing.kvOn(Routes.DOCUMENT_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) { showRecord(Routes.DOCUMENT_DETAIL, Routes.DOCUMENTS, id, ::renderDocumentDetailScreen) }
    }
    routing.kvOn(Routes.STATUTE_QA) {
        requireAuth(routing) { show(Routes.STATUTE_QA, ::renderStatuteQaScreen) }
    }
    routing.kvOn(Routes.MESSAGES) { params ->
        val hash = routeHashOfMatch(Routes.MESSAGES, params.asDynamic().queryString as? String)
        requireAuth(routing) { show(Routes.MESSAGES) { container -> renderMessagesScreen(container, hash) } }
    }
    routing.kvOn(Routes.MAILING_LISTS) { params ->
        val hash = routeHashOfMatch(Routes.MAILING_LISTS, params.asDynamic().queryString as? String)
        requireAuth(routing) { show(Routes.MAILING_LISTS) { container -> renderMailingListsScreen(container, hash) } }
    }
    routing.kvOn(Routes.MAILING_LIST_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        // The role is checked inside the screen, like the "Verwalten" tab.
        requireAuth(routing) { showRecord(Routes.MAILING_LIST_DETAIL, Routes.MAILING_LISTS, id, ::renderMailingListDetailScreen) }
    }
    // V1.9.231 -- legacy alias: a FIXED target (never taken from a parameter, so no open redirect). The address is replaced in place
    // (`replaceState`, no history entry, no `hashchange`), so the Back button never lands on the alias again.
    routing.kvOn(Routes.COMMUNICATION) {
        requireAuth(routing) {
            runCatching { window.history.replaceState(null, "", "#${Routes.MESSAGES}") }
            show(Routes.MESSAGES) { container -> renderMessagesScreen(container, "#${Routes.MESSAGES}") }
        }
    }
    routing.kvOn(Routes.CARPOOL) {
        requireAuth(routing) { show(Routes.CARPOOL, ::renderCarpoolScreen) }
    }
    routing.kvOn(Routes.NOTICE_BOARD) { params ->
        val hash = routeHashOfMatch(Routes.NOTICE_BOARD, params.asDynamic().queryString as? String)
        requireAuth(routing) { show(Routes.NOTICE_BOARD) { container -> renderNoticeBoardScreen(container, hash) } }
    }
    routing.kvOn(Routes.COMMITTEES) {
        requireGovernanceAccess(routing, {
            show(Routes.COMMITTEES, ::renderMembersOnlyNotice)
        }) { show(Routes.COMMITTEES, ::renderCommitteesScreen) }
    }
    routing.kvOn(Routes.MEETINGS) {
        requireGovernanceAccess(
            routing,
            { show(Routes.MEETINGS, ::renderMembersOnlyNotice) },
        ) { show(Routes.MEETINGS, ::renderMeetingsScreen) }
    }
    routing.kvOn(Routes.COMMITTEE_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireGovernanceAccess(routing, { show(Routes.COMMITTEE_DETAIL, ::renderMembersOnlyNotice) }) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.COMMITTEES)
            } else {
                show(Routes.COMMITTEE_DETAIL) { container -> renderCommitteeDetail(container, id) }
            }
        }
    }
    routing.kvOn(Routes.MEETING_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireGovernanceAccess(routing, { show(Routes.MEETING_DETAIL, ::renderMembersOnlyNotice) }) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.MEETINGS)
            } else {
                show(Routes.MEETING_DETAIL) { container -> renderMeetingDetailScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.MEETING_SERIES) {
        requireGovernanceAccess(routing, { show(Routes.MEETING_SERIES, ::renderMembersOnlyNotice) }) { routing.navigate(Routes.COMMITTEES) }
    }
    // Registered before the id route: the literal "new" is never taken for an id.
    routing.kvOn(Routes.MEETING_SERIES_NEW) { params ->
        val hash = routeHashOfMatch(Routes.MEETING_SERIES_NEW, params.asDynamic().queryString as? String)
        val committeeId = parseHashQueryParam(hash, "committee")
        requireGovernanceAccess(routing, { show(Routes.MEETING_SERIES_NEW, ::renderMembersOnlyNotice) }) {
            show(Routes.MEETING_SERIES_NEW) { container -> renderMeetingSeriesNewPage(container, committeeId) }
        }
    }
    routing.kvOn(Routes.MEETING_SERIES_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireGovernanceAccess(routing, {
            show(Routes.MEETING_SERIES_DETAIL, ::renderMembersOnlyNotice)
        }) { showRecord(Routes.MEETING_SERIES_DETAIL, Routes.COMMITTEES, id, ::renderMeetingSeriesDetailPage) }
    }
    routing.kvOn(Routes.TENDERS) {
        requireAuth(routing) { show(Routes.TENDERS) { container -> renderTendersScreen(container) } }
    }
    routing.kvOn(Routes.TENDER_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.TENDERS)
            } else {
                show(Routes.TENDER_DETAIL) { container -> renderTenderDetailScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.MOTIONS) {
        requireGovernanceAccess(routing, {
            show(Routes.MOTIONS, ::renderMembersOnlyNotice)
        }) { show(Routes.MOTIONS) { container -> renderMotionsScreen(container) } }
    }
    routing.kvOn(Routes.MOTION_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireGovernanceAccess(routing, { show(Routes.MOTION_DETAIL, ::renderMembersOnlyNotice) }) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.MOTIONS)
            } else {
                show(Routes.MOTION_DETAIL) { container -> renderMotionDetailScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.ELECTIONS) {
        requireGovernanceAccess(routing, { show(Routes.ELECTIONS, ::renderMembersOnlyNotice) }) {
            show(Routes.ELECTIONS) { container -> renderElectionsScreen(container) }
        }
    }
    routing.kvOn(Routes.ELECTION_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireGovernanceAccess(routing, { show(Routes.ELECTION_DETAIL, ::renderMembersOnlyNotice) }) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.ELECTIONS)
            } else {
                show(Routes.ELECTION_DETAIL) { container -> renderElectionsScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.WRITTEN_RESOLUTIONS) {
        requireGovernanceAccess(routing, { show(Routes.WRITTEN_RESOLUTIONS, ::renderMembersOnlyNotice) }) {
            show(Routes.WRITTEN_RESOLUTIONS) { container -> renderWrittenResolutionsScreen(container) }
        }
    }
    routing.kvOn(Routes.WRITTEN_RESOLUTION_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireGovernanceAccess(routing, { show(Routes.WRITTEN_RESOLUTION_DETAIL, ::renderMembersOnlyNotice) }) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.WRITTEN_RESOLUTIONS)
            } else {
                show(Routes.WRITTEN_RESOLUTION_DETAIL) { container -> renderWrittenResolutionsScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.CONSENSUS) {
        requireGovernanceAccess(routing, { show(Routes.CONSENSUS, ::renderMembersOnlyNotice) }) {
            show(Routes.CONSENSUS) { container -> renderConsensusScreen(container) }
        }
    }
    routing.kvOn(Routes.CONSENSUS_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireGovernanceAccess(routing, { show(Routes.CONSENSUS_DETAIL, ::renderMembersOnlyNotice) }) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.CONSENSUS)
            } else {
                show(Routes.CONSENSUS_DETAIL) { container -> renderConsensusScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.ACTIVISM_NEW) {
        requireAuth(routing) { show(Routes.ACTIVISM_NEW) { container -> renderActivismFormScreen(container) } }
    }
    routing.kvOn(Routes.ACTIVISM_SETTINGS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.ACTIVISM_SETTINGS, ::renderActivismNoticeSettingsScreen)
        }
    }
    routing.kvOn(Routes.ACTIVISM_EDIT) { params ->
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) {
            if (id.isNullOrBlank()) {
                routing.navigate(
                    Routes.ACTIVISM,
                )
            } else {
                show(Routes.ACTIVISM_EDIT) { c -> renderActivismFormScreen(c, id) }
            }
        }
    }
    routing.kvOn(Routes.ACTIVISM_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) {
            if (id.isNullOrBlank()) {
                routing.navigate(
                    Routes.ACTIVISM,
                )
            } else {
                show(Routes.ACTIVISM_DETAIL) { c -> renderActivismDetailScreen(c, id) }
            }
        }
    }
    routing.kvOn(Routes.ACTIVISM) {
        requireAuth(routing) { show(Routes.ACTIVISM, ::renderActivismScreen) }
    }
    routing.kvOn(Routes.POLLS) {
        requireAuth(routing) { show(Routes.POLLS) { container -> renderPollScreen(container) } }
    }
    routing.kvOn(Routes.POLL_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.POLLS)
            } else {
                show(Routes.POLL_DETAIL) { container -> renderPollScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.LEDGER) { params ->
        // Navigo runs this handler BEFORE it pushes the new URL, so `window.location.hash` is still the previous page's here:
        // the deep link (`?tab=`/`?step=`) is taken from the match itself and handed to the screen.
        val hash = ledgerHashOfMatch(params.asDynamic().queryString as? String)
        requireRoleOrChapterTreasurer(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.LEDGER) { container -> renderLedgerScreen(container, hash) }
        }
    }
    routing.kvOn(Routes.LEDGER_ACCOUNT_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireRoleOrChapterTreasurer(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.LEDGER_ACCOUNT_DETAIL, Routes.LEDGER, id, ::renderLedgerAccountDetailScreen)
        }
    }
    routing.kvOn(Routes.LEDGER_JOURNAL_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireRoleOrChapterTreasurer(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.LEDGER_JOURNAL_DETAIL, Routes.LEDGER, id, ::renderLedgerJournalDetailScreen)
        }
    }
    routing.kvOn(Routes.LEDGER_FISCAL_YEAR_DETAIL) { params ->
        val year = (params.asDynamic().data.year as? String)?.toIntOrNull()
        requireAuth(routing) {
            // V1.9.404: the role gate comes BEFORE any RPC; a person without the right is sent to the journal without a message.
            when {
                !AppState.hasRole(AccountRole.TREASURER, AccountRole.ADMIN) -> routing.navigate(ledgerListRoute(LedgerTab.JOURNAL))
                year == null || year !in 1900..9999 -> routing.navigate(ledgerListRoute(LedgerTab.FISCAL_YEARS))
                else -> show(Routes.LEDGER_FISCAL_YEAR_DETAIL) { container -> renderFiscalYearDetailScreen(container, year) }
            }
        }
    }
    routing.kvOn(Routes.FINANCIAL_REPORTS) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.FINANCIAL_REPORTS, ::renderFinancialReportsScreen)
        }
    }
    routing.kvOn(Routes.COMPLIANCE_REPORTS) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.COMPLIANCE_REPORTS, ::renderNonprofitComplianceReportsScreen)
        }
    }
    routing.kvOn(Routes.CASH_AUDIT) {
        requireAuth(routing) { show(Routes.CASH_AUDIT, ::renderCashAuditScreen) }
    }
    routing.kvOn(Routes.CASH_AUDIT_JOURNAL_DETAIL) { params ->
        val grant = params.asDynamic().data.grant as? String
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) {
            show(Routes.CASH_AUDIT) { container -> renderCashAuditEntryScreen(container, grant.orEmpty(), id.orEmpty()) }
        }
    }
    routing.kvOn(Routes.COLLECTIVE_RECEIPTS) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.COLLECTIVE_RECEIPTS, ::renderCollectiveReceiptsScreen)
        }
    }
    routing.kvOn(Routes.PARTY_REPORT) { params ->
        val requestedTab = partgTabOfQuery(params.asDynamic().queryString as? String)
        requireRoleOrChapterTreasurer(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.PARTY_REPORT) { container -> renderPartyReportScreen(container, requestedTab) }
        }
    }
    routing.kvOn(Routes.COST_CENTERS) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.COST_CENTERS, ::renderCostCentersScreen)
        }
    }
    routing.kvOn(Routes.DONORS) { params ->
        val hash = routeHashOfMatch(Routes.DONORS, params.asDynamic().queryString as? String)
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.DONORS) { container -> renderDonorsScreen(container, hash) }
        }
    }
    routing.kvOn(Routes.DONOR_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.DONOR_DETAIL, Routes.DONORS, id, ::renderDonorDetailScreen)
        }
    }
    routing.kvOn(Routes.AUDIT_LOG) { params ->
        val hash = routeHashOfMatch(Routes.AUDIT_LOG, params.asDynamic().queryString as? String)
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.AUDIT_LOG) { container -> renderAuditLogScreen(container, hash) }
        }
    }
    routing.kvOn(Routes.AUDIT_LOG_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.AUDIT_LOG_DETAIL, Routes.AUDIT_LOG, id, ::renderAuditLogDetailScreen)
        }
    }
    routing.kvOn(Routes.BACKUP) {
        requireRole(routing, AccountRole.ADMIN) { show(Routes.BACKUP, ::renderBackupScreen) }
    }
    routing.kvOn(Routes.AGREEMENT_TEXTS) {
        requireRole(routing, AccountRole.ADMIN) { show(Routes.AGREEMENT_TEXTS, ::renderAgreementTextsScreen) }
    }
    routing.kvOn(Routes.AGREEMENT_TEXTS_DETAIL) { params ->
        val kindId = params.asDynamic().data.kind as? String
        requireRole(routing, AccountRole.ADMIN) {
            if (kindId.isNullOrBlank()) {
                routing.navigate(Routes.AGREEMENT_TEXTS)
            } else {
                show(Routes.AGREEMENT_TEXTS_DETAIL) { container -> renderAgreementTextDetailRoute(container, kindId) }
            }
        }
    }
    routing.kvOn(Routes.EMBED_INTEGRATION) {
        requireRole(routing, AccountRole.ADMIN) { show(Routes.EMBED_INTEGRATION, ::renderEmbedIntegrationScreen) }
    }
    routing.kvOn(Routes.DSGVO_COMPLIANCE) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.DSGVO_COMPLIANCE, ::renderDsgvoComplianceScreen)
        }
    }
    routing.kvOn(Routes.DSGVO_RIGHTS) {
        requireAuth(routing) { show(Routes.DSGVO_RIGHTS, ::renderDsgvoRightsScreen) }
    }
    routing.kvOn(Routes.BOARD_MEMBERSHIP) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.BOARD_MEMBERSHIP, ::renderBoardMembershipScreen)
        }
    }
    routing.kvOn(Routes.POSTAL_MAIL) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.POSTAL_MAIL, ::renderPostalMailScreen)
        }
    }
    routing.kvOn(Routes.LTR_LEDGER) {
        requireAuth(routing) { show(Routes.LTR_LEDGER, ::renderLtrLedgerScreen) }
    }
    routing.kvOn(Routes.CROWDFUNDING) {
        requireAuth(routing) { show(Routes.CROWDFUNDING, ::renderCrowdfundingScreen) }
    }
    routing.kvOn(Routes.AUCTION) {
        requireAuth(routing) { show(Routes.AUCTION, ::renderAuctionScreen) }
    }
    // V1.9.322: the id is read off Navigo's own `Match.data`; a visitor who is not signed in comes back after the login (narrow sessionStorage return).
    routing.kvOn(Routes.AUCTION_HINT) { params ->
        val id = params.asDynamic().data.id as? String
        if (!AppState.isAuthenticated) {
            rememberAuctionHintReturn(id)
            routing.navigate(Routes.LOGIN)
        } else {
            show(Routes.AUCTION_HINT) { container -> renderAuctionHintScreen(container, id) }
        }
    }
    routing.kvOn(Routes.POLITICIANS) {
        requireAuth(routing) { show(Routes.POLITICIANS, ::renderPoliticianScreen) }
    }
    routing.kvOn(Routes.PRICE_ORACLE) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.PRICE_ORACLE, ::renderPriceOracleScreen)
        }
    }
    routing.kvOn(Routes.CONFERENCE) {
        requireAuth(routing) { show(Routes.CONFERENCE, ::renderConferenceScreen) }
    }
    // V1.5.1 Mobile App -- same `:id`-via-`Match.data` shape as [Routes.SOCIAL_NETWORK_POST]
    // above; see that route's own comment for why `kvOn`'s handler needs the one `asDynamic()`
    // cast here too. A missing/blank `roomId` falls back to the plain room list rather than
    // failing -- same defensive shape [Routes.SOCIAL_NETWORK_POST] uses for a missing `id`.
    routing.kvOn(Routes.CONFERENCE_ROOM) { params ->
        val roomId = params.asDynamic().data.roomId as? String
        requireAuth(routing) {
            show(Routes.CONFERENCE_ROOM) { container -> renderConferenceScreen(container, roomId) }
        }
    }
    routing.kvOn(Routes.ROOM_POLL_VIEWER) { params ->
        val roomId = params.asDynamic().data.roomId as? String
        show(Routes.ROOM_POLL_VIEWER) { c -> renderRoomPollViewerScreen(c, roomId, authenticated = AppState.isAuthenticated) }
    }
    // V1.9.113 -- the member's entry into an event's online conference (the server decides, see Routes.EVENT_CONFERENCE).
    routing.kvOn(Routes.EVENT_CONFERENCE) { params ->
        val eventId = params.asDynamic().data.eventId as? String
        requireAuth(routing) {
            if (eventId.isNullOrBlank()) {
                routing.navigate(Routes.MY_EVENTS)
            } else {
                show(Routes.EVENT_CONFERENCE) { container -> renderConferenceScreen(container, autoJoinEventId = eventId) }
            }
        }
    }
    // V1.9.113 -- public (no requireAuth): the join page of an event for people with or without an account.
    routing.kvOn(Routes.EVENT_JOIN) { params ->
        val slug = params.asDynamic().data.slug as? String
        show(Routes.EVENT_JOIN) { container -> renderEventJoinScreen(container, slug) }
    }
    // V1.9.62 -- the room route is registered BEFORE the list route (same order as the conference).
    routing.kvOn(Routes.ENCOUNTER_SPACE) { params ->
        val spaceId = params.asDynamic().data.spaceId as? String
        requireAuth(routing) {
            if (spaceId.isNullOrBlank()) {
                routing.navigate(Routes.ENCOUNTER)
            } else {
                show(Routes.ENCOUNTER_SPACE) { container -> renderEncounterServiceView(container, spaceId) }
            }
        }
    }
    routing.kvOn(Routes.ENCOUNTER) {
        requireAuth(routing) { show(Routes.ENCOUNTER, ::renderEncounterSpaceScreen) }
    }
    routing.kvOn(Routes.CONFERENCE_STREAM_DESTINATIONS) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.CONFERENCE_STREAM_DESTINATIONS, ::renderConferenceStreamDestinationsScreen)
        }
    }
    // V1.9.244: the longer path is registered first (no prefix confusion with /organization).
    routing.kvOn(Routes.ORGANIZATION_PARTNER_SERVERS) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.ORGANIZATION_PARTNER_SERVERS, ::renderPartnerServersScreen)
        }
    }
    routing.kvOn(Routes.ORGANIZATION_FEDERATION) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.ORGANIZATION_FEDERATION) { container -> renderFederationScreen(container, hashQueryParam("tab")) }
        }
    }
    routing.kvOn(Routes.ORGANIZATION) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.ORGANIZATION) { container -> renderOrganizationScreen(container, hashQueryParam("section")) }
        }
    }
    routing.kvOn(Routes.SOCIAL_NETWORK) {
        requireAuth(routing) { show(Routes.SOCIAL_NETWORK, ::renderSocialNetworkScreen) }
    }
    // Welle V1.8.2b -- see Routes.AI_DRAFTS KDoc: authenticated like every other member screen,
    // never conditioned on mcpEnabled/mcpWriteEnabled here (those only ever hide the sidebar entry).
    routing.kvOn(Routes.AI_DRAFTS) {
        requireAuth(routing) { show(Routes.AI_DRAFTS, ::renderAiDraftsScreen) }
    }
    // Welle V1.1.2: `:id` is read off Navigo's own `Match.data` object -- `kvOn`'s handler is typed
    // `Any` (an external/dynamic Navigo `Match`), so this is the one unavoidable `asDynamic()` cast
    // in this file; every OTHER route above uses the id-less `kvOn(String) { ... }` overload.
    routing.kvOn(Routes.SOCIAL_NETWORK_POST) { params ->
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.SOCIAL_NETWORK)
            } else {
                show(Routes.SOCIAL_NETWORK_POST) { container -> renderSocialThreadScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.SOCIAL_MODERATION) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.SOCIAL_MODERATION, ::renderSocialModerationScreen)
        }
    }
    routing.kvOn(Routes.SEPA_MANDATES) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.SEPA_MANDATES, ::renderSepaMandatesScreen)
        }
    }
    routing.kvOn(Routes.SEPA_BATCHES) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.SEPA_BATCHES, ::renderSepaBatchesScreen)
        }
    }
    routing.kvOn(Routes.SEPA_BATCH_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.SEPA_BATCH_DETAIL, Routes.SEPA_BATCHES, id, ::renderSepaBatchDetailScreen)
        }
    }
    routing.kvOn(Routes.SEPA_SETTINGS) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.SEPA_SETTINGS, ::renderSepaSettingsScreen)
        }
    }
    routing.kvOn(Routes.DUNNING_CASES) { params ->
        val hash = routeHashOfMatch(Routes.DUNNING_CASES, params.asDynamic().queryString as? String)
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.DUNNING_CASES) { container -> renderDunningCasesScreen(container, hash) }
        }
    }
    routing.kvOn(Routes.DUNNING_CASE_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.DUNNING_CASE_DETAIL, Routes.DUNNING_CASES, id, ::renderDunningCaseDetailScreen)
        }
    }
    routing.kvOn(Routes.DUNNING_SETTINGS) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.DUNNING_SETTINGS, ::renderDunningSettingsScreen)
        }
    }
    routing.kvOn(Routes.OPEN_ITEMS) { params ->
        val hash = routeHashOfMatch(Routes.OPEN_ITEMS, params.asDynamic().queryString as? String)
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            // V1.9.355: old `?item=<uuid>` links lead to the page of that item.
            val redirect = legacyRecordRedirect(hash, "item", Routes.OPEN_ITEMS)
            if (redirect != null) {
                kotlinx.browser.window.history
                    .replaceState(null, "", "#$redirect")
                show(Routes.OPEN_ITEM_DETAIL) { container ->
                    renderOpenItemDetailScreen(container, parseHashQueryParam(hash, "item").orEmpty())
                }
            } else {
                show(Routes.OPEN_ITEMS) { container -> renderOpenItemsScreen(container, hash) }
            }
        }
    }
    routing.kvOn(Routes.OPEN_ITEM_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.OPEN_ITEM_DETAIL, Routes.OPEN_ITEMS, id, ::renderOpenItemDetailScreen)
        }
    }
    routing.kvOn(Routes.RECEIVABLE_DUNNING_SETTINGS) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.RECEIVABLE_DUNNING_SETTINGS, ::renderReceivableDunningSettingsScreen)
        }
    }
    // V1.2.3 Echter SMTP-Versand, Option B -- deliberately UNGUARDED, see Routes.PASSWORD_RESET/
    // Routes.VERIFY_EMAIL KDoc. Navigo matches the path portion only; the "?token=..." query is
    // read separately via [hashQueryParam] inside each screen, not off the route match itself.
    routing.kvOn(Routes.PASSWORD_RESET) {
        show(Routes.PASSWORD_RESET) { container -> renderPasswordResetScreen(container, hashQueryParam("token")) }
    }
    routing.kvOn(Routes.VERIFY_EMAIL) {
        show(Routes.VERIFY_EMAIL) { container -> renderVerifyEmailScreen(container, hashQueryParam("token")) }
    }
    // Welle V1.9.56 -- unguarded like the two above (a logged-out visitor clicks a mail link).
    routing.kvOn(Routes.CONFIRM_EMAIL) {
        show(Routes.CONFIRM_EMAIL) { container -> renderConfirmEmailScreen(container, hashQueryParam("token")) }
    }
    routing.kvOn(Routes.VERIFY_NEW_EMAIL) {
        show(Routes.VERIFY_NEW_EMAIL) { container -> renderVerifyNewEmailScreen(container, hashQueryParam("token")) }
    }
    routing.kvOn(Routes.REVOKE_EMAIL_CHANGE) {
        show(Routes.REVOKE_EMAIL_CHANGE) { container -> renderRevokeEmailChangeScreen(container, hashQueryParam("token")) }
    }
    // Welle V1.9.57 -- unguarded like the three above.
    routing.kvOn(Routes.PRIVILEGED_ACTION_VETO) {
        show(Routes.PRIVILEGED_ACTION_VETO) { container -> renderPrivilegedActionVetoScreen(container, hashQueryParam("token")) }
    }
    routing.kvOn(Routes.DONATE) {
        requireAuth(routing) { show(Routes.DONATE, ::renderDonationCheckoutScreen) }
    }
    routing.kvOn(Routes.PAYMENT_RETURN) {
        requireAuth(routing) {
            show(Routes.PAYMENT_RETURN) { container ->
                renderPaymentReturnScreen(container, hashQueryParam("session"), hashQueryParam("cancelled"))
            }
        }
    }
    routing.kvOn(Routes.PAYMENT_TRANSACTIONS) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.PAYMENT_TRANSACTIONS, ::renderPaymentTransactionsScreen)
        }
    }
    routing.kvOn(Routes.PAYMENT_GATEWAY_SETTINGS) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.PAYMENT_GATEWAY_SETTINGS, ::renderPaymentGatewaySettingsScreen)
        }
    }
    routing.kvOn(Routes.API_KEYS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.API_KEYS, ::renderApiKeysScreen)
        }
    }
    routing.kvOn(Routes.CRM) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.CRM, ::renderCrmContactsScreen)
        }
    }
    routing.kvOn(Routes.MEMBER_LUPABB_SYNC) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.MEMBER_LUPABB_SYNC, ::renderLupaSyncScreen)
        }
    }
    routing.kvOn(Routes.MEMBER_IMPORT) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.MEMBER_IMPORT, ::renderMemberImportScreen)
        }
    }
    routing.kvOn(Routes.EVENT_MANAGEMENT) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.EVENT_MANAGEMENT, ::renderEventsScreen)
        }
    }
    routing.kvOn(Routes.EVENT_IMPORT) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.EVENT_IMPORT, ::renderEventImportScreen)
        }
    }
    // V1.9.204: AFTER the literal /events/import. The handler guards the literal once more, should the router ever try this one first.
    // V1.9.229: signed in is enough -- the server decides (manageScope): BOARD/ADMIN manage, an officer of the announced Sitzung's committee
    // gets the limited view, everybody else is sent on to the member events.
    routing.kvOn(Routes.EVENT_DETAIL) { params ->
        val id = params.asDynamic().data.id as? String
        requireAuth(routing) {
            when {
                id.isNullOrBlank() -> routing.navigate(Routes.EVENT_MANAGEMENT)
                id == "import" -> routing.navigate(Routes.EVENT_IMPORT)
                else -> show(Routes.EVENT_DETAIL) { container -> renderEventDetailScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.ARTICLE_IMPORT) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.ARTICLE_IMPORT, ::renderArticleImportScreen)
        }
    }
    routing.kvOn(Routes.EVENT_CHECKIN) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.EVENT_CHECKIN, ::renderEventCheckInSelectionScreen)
        }
    }
    routing.kvOn(Routes.EVENT_ROOMS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.EVENT_ROOMS, ::renderEventRoomsScreen)
        }
    }
    routing.kvOn(Routes.CATERING) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.CATERING, ::renderCateringScreen)
        }
    }
    routing.kvOn(Routes.EVENT_VOLUNTEERS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.EVENT_VOLUNTEERS, ::renderEventVolunteerShiftsScreen)
        }
    }
    routing.kvOn(Routes.MY_VOLUNTEER_SHIFTS) {
        requireAuth(routing) { show(Routes.MY_VOLUNTEER_SHIFTS, ::renderMyVolunteerShiftsScreen) }
    }
    routing.kvOn(Routes.MY_EVENTS) {
        requireAuth(routing) { show(Routes.MY_EVENTS, ::renderMemberEventsScreen) }
    }
    // `:id` read off Navigo's own `Match.data`, same idiom as `Routes.SOCIAL_NETWORK_POST` above.
    routing.kvOn(Routes.EVENT_CHECKIN_EVENT) { params ->
        val id = params.asDynamic().data.id as? String
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            if (id.isNullOrBlank()) {
                routing.navigate(Routes.EVENT_CHECKIN)
            } else {
                show(Routes.EVENT_CHECKIN_EVENT) { container -> renderEventCheckInScreen(container, id) }
            }
        }
    }
    routing.kvOn(Routes.MEMBER_FINANCES) {
        requireAuth(routing) {
            show(Routes.MEMBER_FINANCES) { container -> renderMemberFinancialHistoryScreen(container, hashQueryParam("member")) }
        }
    }
    routing.kvOn(Routes.MEMBER_ANNIVERSARIES) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.MEMBER_ANNIVERSARIES, ::renderMemberAnniversariesScreen)
        }
    }
    routing.kvOn(Routes.MEMBER_HONORS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.MEMBER_HONORS) { container -> renderMemberHonorsScreen(container, hashQueryParam("member")) }
        }
    }
    routing.kvOn(Routes.MEMBER_FAMILIES) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.MEMBER_FAMILIES) { container -> renderMemberFamiliesScreen(container, hashQueryParam("family")) }
        }
    }
    routing.kvOn(Routes.MEMBER_MAP) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.MEMBER_MAP, ::renderMemberMapScreen)
        }
    }
    routing.kvOn(Routes.MEMBER_STATISTICS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.MEMBER_STATISTICS, ::renderMemberStatisticsScreen)
        }
    }
    routing.kvOn(Routes.MAIL_DELIVERY) {
        requireRole(routing, AccountRole.ADMIN) {
            show(Routes.MAIL_DELIVERY, ::renderMailDeliveryStatusScreen)
        }
    }
    // The line route is registered BEFORE the import route (more specific first).
    routing.kvOn(Routes.BANK_IMPORT_LINE) { params ->
        val importId = params.asDynamic().data.importId as? String
        val lineId = params.asDynamic().data.lineId as? String
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            if (importId.isNullOrBlank() || lineId.isNullOrBlank()) {
                routing.navigate(Routes.BANK_IMPORT)
            } else {
                show(Routes.BANK_IMPORT_LINE) { container -> renderBankImportLineScreen(container, importId, lineId) }
            }
        }
    }
    routing.kvOn(Routes.BANK_IMPORT_DETAIL) { params ->
        val id = params.asDynamic().data.importId as? String
        val query = params.asDynamic().queryString as? String
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            showRecord(Routes.BANK_IMPORT_DETAIL, Routes.BANK_IMPORT, id) { container, importId ->
                renderBankImportDetailScreen(container, importId, routeHashOfMatch(detailRoute(Routes.BANK_IMPORT, importId), query))
            }
        }
    }
    routing.kvOn(Routes.BANK_IMPORT) { params ->
        val hash = routeHashOfMatch(Routes.BANK_IMPORT, params.asDynamic().queryString as? String)
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            // V1.9.355: old `?import=<uuid>` links lead to the page of that import.
            val redirect = legacyRecordRedirect(hash, "import", Routes.BANK_IMPORT)
            if (redirect != null) {
                kotlinx.browser.window.history
                    .replaceState(null, "", "#$redirect")
                show(Routes.BANK_IMPORT_DETAIL) { container ->
                    renderBankImportDetailScreen(container, parseHashQueryParam(hash, "import").orEmpty())
                }
            } else {
                show(Routes.BANK_IMPORT, ::renderBankStatementImportScreen)
            }
        }
    }
    routing.kvOn(Routes.BANK_ACCOUNTS) {
        requireRole(routing, AccountRole.TREASURER, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.BANK_ACCOUNTS, ::renderBankAccountsScreen)
        }
    }
    routing.kvOn(Routes.MEMBERSHIP_TIERS) {
        // TREASURER/ADMIN only -- NOT the TREASURER/BOARD/ADMIN of the neighbouring FINANCE routes, see Routes.MEMBERSHIP_TIERS KDoc.
        requireRole(routing, AccountRole.TREASURER, AccountRole.ADMIN) {
            show(Routes.MEMBERSHIP_TIERS, ::renderMembershipTiersScreen)
        }
    }
    routing.kvOn(Routes.CONTRIBUTION_RELIEF) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.CONTRIBUTION_RELIEF, ::renderContributionReliefQueueScreen)
        }
    }
    routing.kvOn(Routes.TRAVEL_EXPENSES) {
        requireAuth(routing) {
            show(Routes.TRAVEL_EXPENSES) { container -> renderTravelExpenseScreen(container, hashQueryParam("report")) }
        }
    }
    routing.kvOn(Routes.TRAVEL_EXPENSE_APPROVALS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.TRAVEL_EXPENSE_APPROVALS, ::renderTravelExpenseApprovalsScreen)
        }
    }
    routing.kvOn(Routes.TRAVEL_EXPENSE_SETTINGS) {
        // V1.9.199: BOARD may manage the organisation documents here; the settings form itself stays ADMIN-only (server-enforced too).
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.TRAVEL_EXPENSE_SETTINGS, ::renderTravelExpenseSettingsScreen)
        }
    }
    routing.kvOn(Routes.VOLUNTEER_ALLOWANCES) {
        requireAuth(routing) {
            show(Routes.VOLUNTEER_ALLOWANCES) { container -> renderVolunteerAllowanceScreen(container, hashQueryParam("payment")) }
        }
    }
    routing.kvOn(Routes.VOLUNTEER_ALLOWANCE_APPROVALS) {
        requireRole(routing, AccountRole.BOARD, AccountRole.ADMIN) {
            show(Routes.VOLUNTEER_ALLOWANCE_APPROVALS, ::renderVolunteerAllowanceApprovalsScreen)
        }
    }
    // Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" -- requireAuth, same posture as
    // TRAVEL_EXPENSES/VOLUNTEER_ALLOWANCES: the additional BOARD/ADMIN tabs inside the screen are
    // gated by role INSIDE renderArticlesScreen, not by a second route.
    routing.kvOn(Routes.ARTICLES) {
        requireAuth(routing) { show(Routes.ARTICLES, ::renderArticlesScreen) }
    }
    routing.kvOn(Routes.MEMBER_FINDER) {
        requireAuth(routing) { show(Routes.MEMBER_FINDER, ::renderMemberFinderScreen) }
    }
    // Room polls, wave B: the start page an SSO / federation round trip lands on continues to the viewer page when one is remembered.
    routing.kvOn("/") {
        if (AppState.isAuthenticated) {
            if (!continueToRoomPollViewer() && !continueToAuctionHint()) routing.navigate(Routes.DASHBOARD)
        } else {
            routing.navigate(Routes.LOGIN)
        }
    }
    routing.notFound(handler = {
        if (AppState.isAuthenticated) {
            if (!continueToRoomPollViewer() && !continueToAuctionHint()) routing.navigate(Routes.DASHBOARD)
        } else {
            routing.navigate(Routes.LOGIN)
        }
    })

    routing.kvResolve()
}

/** Pure guard predicate -- see [ValidationTest] for coverage (no DOM/router dependency). */
fun isRouteAllowed(
    authenticated: Boolean,
    callerRole: AccountRole?,
    requiredRoles: Set<AccountRole>,
): Boolean {
    if (!authenticated) return false
    if (requiredRoles.isEmpty()) return true
    return callerRole in requiredRoles
}

/**
 * V1.9.388 (SEC-03): the governance pages are for organization members only. A signed-in person of another status sees the notice instead
 * of an empty table or an error toast; the server refuses the same calls with the same text.
 */
private inline fun requireGovernanceAccess(
    routing: Routing,
    showNotice: () -> Unit,
    body: () -> Unit,
) {
    requireAuth(routing) {
        if (AppState.session?.status in MemberStatusSets.GOVERNANCE_READER) body() else showNotice()
    }
}

private inline fun requireAuth(
    routing: Routing,
    body: () -> Unit,
) {
    if (!AppState.isAuthenticated) {
        PendingRoute.rememberCurrentRoute()
        routing.navigate(Routes.LOGIN)
    } else {
        body()
    }
}

/**
 * Accounting UI wave design review, "Additional decision not on the original list": the denial
 * copy used to hardcode "...nur für Vorstand/Admin sichtbar", written when [MEMBERS] was the only
 * `requireRole`-gated route (BOARD/ADMIN). Reusing it verbatim for the new Accounting routes
 * (TREASURER/BOARD/ADMIN) would show a MEMBER an inaccurate role list, so the message is
 * generalized to be role-neutral -- applies retroactively to `/members` too with no loss of
 * meaning.
 */
private inline fun requireRole(
    routing: Routing,
    vararg roles: AccountRole,
    body: () -> Unit,
) {
    if (!AppState.isAuthenticated) {
        PendingRoute.rememberCurrentRoute()
        routing.navigate(Routes.LOGIN)
    } else if (!AppState.hasRole(*roles)) {
        notifyError(tr("Kein Zugriff -- für diesen Bereich fehlt Ihnen die Berechtigung."))
        routing.navigate(Routes.DASHBOARD)
    } else {
        body()
    }
}

/**
 * V1.9.289 (R4a) -- like [requireRole], but a plain member with an active chapter-treasurer grant also passes (the session lists their chapters).
 * Only the DOOR: the server decides on every call what the chapter treasurer may read or write.
 */
private inline fun requireRoleOrChapterTreasurer(
    routing: Routing,
    vararg roles: AccountRole,
    body: () -> Unit,
) {
    if (!AppState.isAuthenticated) {
        PendingRoute.rememberCurrentRoute()
        routing.navigate(Routes.LOGIN)
    } else if (!AppState.hasRole(*roles) && AppState.session?.chapterTreasurerScopes.isNullOrEmpty()) {
        notifyError(tr("Kein Zugriff -- für diesen Bereich fehlt Ihnen die Berechtigung."))
        routing.navigate(Routes.DASHBOARD)
    } else {
        body()
    }
}

/**
 * V1.2.3 Echter SMTP-Versand, Option B -- reads a query parameter out of the CURRENT hash
 * fragment (e.g. `#/password-reset?token=abc123` -> `"abc123"`), never off
 * `window.location.search` (that is the actual-URL query string, always empty for this hash-
 * routed SPA -- see this file's own top KDoc "the fragment never leaves the browser"). Deliberately
 * hand-rolled string splitting rather than `URLSearchParams(window.location.hash)` -- the latter
 * would need the leading `#` stripped and a base first ("#/x?y=z" is not a valid standalone URL
 * query string on every browser's `URLSearchParams` implementation), and this SPA's hash values are
 * simple enough (no nested "&"/"=" inside a value) that hand-rolled parsing is both correct and the
 * smaller surface. Returns `null` if the current hash has no query part or no matching key.
 */
private fun hashQueryParam(name: String): String? = parseHashQueryParam(kotlinx.browser.window.location.hash, name)

/**
 * The pure, DOM-independent parsing core of [hashQueryParam] -- split out (and lifted to
 * `internal`, same precedent as [NavRouteMatch]) purely so it is unit-testable without ever
 * touching `kotlinx.browser.window.location`, matching the "pure, DOM-independent functions" test
 * scope [ValidationTest]'s own KDoc documents for this module. [hashQueryParam] itself stays a
 * thin, untested one-liner around this.
 */
internal fun parseHashQueryParam(
    hash: String,
    name: String,
): String? {
    val queryStart = hash.indexOf('?')
    if (queryStart < 0) return null
    val query = hash.substring(queryStart + 1)
    for (pair in query.split("&")) {
        val eq = pair.indexOf('=')
        if (eq < 0) continue
        val key = pair.substring(0, eq)
        if (key == name) {
            return jsDecodeUriComponent(pair.substring(eq + 1))
        }
    }
    return null
}

/**
 * V1.9.89: strict variant of [parseHashQueryParam] for security-relevant values (`returnTo`). Unlike the lenient
 * parser it never falls back to the raw value: a decode error yields `null`, and so does a duplicated key (an
 * ambiguity is treated fail-closed). The lenient parser and [jsDecodeUriComponent] stay untouched (other deep links rely on them).
 */
internal fun parseHashQueryParamStrict(
    hash: String,
    name: String,
): String? {
    val queryStart = hash.indexOf('?')
    if (queryStart < 0) return null
    var found: String? = null
    var count = 0
    for (pair in hash.substring(queryStart + 1).split("&")) {
        val eq = pair.indexOf('=')
        if (eq < 0 || pair.substring(0, eq) != name) continue
        count++
        found = pair.substring(eq + 1)
    }
    if (count != 1) return null
    return try {
        decodeURIComponent(found!!)
    } catch (e: Throwable) {
        null
    }
}

/** Leaves the login route for the validated `returnTo` of the current hash, if there is one. `true` = the page is being left. */
internal fun continueToReturnTo(): Boolean {
    val returnTo = currentReturnTo() ?: return false
    return navigateToReturnTo(returnTo)
}

/** The validated `returnTo` of the current hash (decoded exactly once), or `null`. */
internal fun currentReturnTo(): String? = safeReturnTo(parseHashQueryParamStrict(kotlinx.browser.window.location.hash, "returnTo"))

/** Binds to the JS global `decodeURIComponent` -- there is no Kotlin/JS stdlib wrapper for it. */
private external fun decodeURIComponent(encodedURI: String): String

private fun jsDecodeUriComponent(value: String): String =
    try {
        decodeURIComponent(value)
    } catch (e: Throwable) {
        value
    }
