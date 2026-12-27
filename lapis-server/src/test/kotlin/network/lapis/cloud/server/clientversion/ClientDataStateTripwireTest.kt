package network.lapis.cloud.server.clientversion

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * R34 ratchet (W5, V1.4.31): a screen that READS from the server shows its load as one of the shared states (loading text, error with
 * "Erneut versuchen", empty text, content) -- `dataSection`, or the building blocks `dataSectionViews`/`dataErrorState`. A static scan
 * cannot prove a screen does that; what it can do is count the read calls of every client file that uses NONE of those building
 * blocks, and let that number only go down. The list of files below is the ledger of what is still to migrate.
 *
 * A "read call" is `rpcService<..>().<name>(` where the name starts with list/get/find/load/search/read/fetch/current/my/status/count/
 * summary/preview/resolve/history. The scan is a floor, not a ceiling: a load through a helper or an unusual verb is not seen. It is also
 * FILE-granular (audit V1.4.31): a file with ONE state block counts as migrated even if it reads elsewhere without one -- so "0 reads outside a
 * state region" for a migrated file means "has a state block", not "every read of it is inside one". Counting per read would need the
 * region boundaries, which a text scan cannot see.
 * Gradle runs server tests with `lapis-server` as the working directory.
 */
private val CLIENT_SOURCES =
    File("../lapis-client/src/jsMain/kotlin")
        .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin") }

private val READ_CALL =
    Regex(
        """rpcService<\w+>\(\)\s*\.\s*(?:list|get|find|load|search|read|fetch|current|my|status|count|summary|preview|resolve|history)\w*\(""",
    )

private val STATE_BLOCK = Regex("""\b(?:dataSection|dataSectionViews|dataErrorState)\b""")

private fun isCommentLine(line: String): Boolean = line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

/** Read calls per file, for files that use no state block at all. */
private fun readsOutsideStateRegions(files: List<File>): Map<String, Int> =
    files
        .associate { file ->
            val code = file.readLines().filterNot { isCommentLine(it) }.joinToString("\n")
            file.name to if (STATE_BLOCK.containsMatchIn(code)) 0 else READ_CALL.findAll(code).count()
        }.filterValues { it > 0 }

/**
 * Measured after W5's migration (PostalMail, EventRooms, Catering, MyVolunteerShifts, the LTR balance strip). Only ever lowered,
 * with TWO documented exceptions: Welle V1.4.36 "Nachrichten-/Artikel-Modul, Folgewelle" adds ONE more fire-and-forget sidebar-badge
 * read in `Sidebar.kt` (`listSubmittedArticles().size`, the same `runCatching`/`AppScope.launch`/no-state-block shape
 * `reliefLink`/`travelExpenseLink`/the volunteer-allowance counter already establish there) -- a background badge count has no
 * sensible `dataSection`/`dataErrorState` presentation (there is no visible "loading"/"error" state for a sidebar number), so this
 * is not migration debt, it is the same accepted shape as its three siblings, one more time. 147 -> 148.
 * Welle V1.9.12 "Mitfahrzentrale" turns `CommunicationScreen.kt`'s `renderInbox` from a bare `unreadCount()` (not matched by
 * [READ_CALL] at all -- "unreadCount" starts with neither "count" nor any other listed prefix) into a real message list via
 * `listInbox()` (which IS matched -- starts with "list"), one more read call in a file this wave does not otherwise migrate onto
 * `dataSection`. 148 -> 149.
 * Follow-up wave "Wiederkehrende Veranstaltungen: Client/iCal/i18n" adds ONE more, independently of the above (both landed on
 * separate branches from the same 148 baseline, merged together here): `EventSeriesEditor.kt`'s debounced `previewSeries(`
 * live-preview call (400ms after every keystroke/selection change in the recurrence editor) has the same "no sensible
 * loading/error state" shape as the accepted badge reads above -- the live sentence it feeds simply stays blank until the next
 * successful response, exactly like a badge count staying at its last value. 149 -> 150.
 * Welle V1.9.15 "SuperMailer" adds ONE more, in the new `MailingHtmlEditor.kt` (a new file, hence 44 -> 45 files too): the editor's
 * "Vorschau" action calls `previewMailingHtml(` on demand from a button inside `runGuardedAction`. Like the debounced series preview
 * above it is a user-triggered, stateless computation with no list to show a loading/empty/error state for -- a failure already
 * toasts through `guarded`, and the preview box simply stays as it was. 150 -> 151.
 * Welle V1.9.25 "Abstimmen im Konferenzraum" adds TWO, both in the new `ConferenceVotePanel.kt` (a new file, hence 45 -> 46 files too): the
 * 5-second `getRoomVotingState(` poll and the on-demand `getElection(` load behind "Zur Wahlkabine". Neither has a sensible `dataSection`:
 * the poll runs in the background and deliberately shows NO error (a failed poll leaves the list as it was and, after three misses in a
 * row, a calm "Status wird aktualisiert" line replaces the toast a `dataErrorState` would be); the booth load is a one-shot action whose
 * failure is a plain inline note and whose success replaces the whole overview. Same accepted shape as the badge reads above.
 * 151 -> 153.
 * Welle V1.9.82 "Veranstaltungs-Feed, Archiv und Import" adds ONE more, in the new `EventImportScreen.kt` (a new file, hence 46 -> 47 files
 * too): the "Vorschau prüfen" action calls `previewEventImport(` on demand. Same accepted shape as `MailingHtmlEditor.kt`'s `previewMailingHtml(`
 * above: a user-triggered, stateless dry run with no list to load, so no loading/empty/error state to present -- a failure already toasts
 * through `guarded` and the screen simply stays in the editor. (The method name starts with "preview", which [READ_CALL] counts as a read.)
 * 153 -> 154.
 * Welle V1.9.101 "Mitgliederversammlung bereinigen" REMOVES two member-directory reads from `MeetingsScreen.kt` (`listMembers()` of the creation form
 * and of the meeting detail; `MotionsScreen.kt` swaps its `listMembers()` for `getCurrentMember()`, net zero) and adds FOUR accepted ones: in
 * `CommitteesScreen.kt` the stateless number N (`countGeneralAssemblyEligible(`, deliberately WITHOUT an error state: a failed count only drops the
 * figure from the sentence) and the roster read of the new assembly view (`listCommitteeMembers(`, the same call the old roster made, now once
 * more for the assembly's own view), in `MeetingsScreen.kt` the same N for the invitation (`countGeneralAssemblyEligible(`, net the file went
 * 7 -> 6), and in the new `RemoteMemberPicker.kt` (a new file, hence 47 -> 48 files) the person search itself (`searchCommitteeCandidates(`: a
 * debounced, user-triggered dropdown whose empty/failed states live inside the list, a failure toasts through `guarded`). 154 -> 156.
 * Welle V1.9.102 "Gremien, Welle B" adds ONE more in `CommitteesScreen.kt`: the notice band's `getCommitteeAutoEndNotice(` read. It is a
 * supplementary hint above the committee list, not the screen's content: a failed load toasts through `guarded` and the band simply stays
 * hidden, so there is no loading/empty/error state to show (an empty notice is deliberately invisible). Same accepted shape as the badge
 * reads above. 156 -> 157.
 * Welle V1.9.105 "Artikel-Import" adds ONE more, in the new `ArticleImportScreen.kt` (a new file, hence 48 -> 49 files): the "Vorschau prüfen"
 * action calls `previewArticleImport(` on demand -- the same accepted shape as `EventImportScreen.kt`'s `previewEventImport(` above (a
 * user-triggered, stateless dry run: a failure toasts through `guarded` and the screen stays in the editor). 157 -> 158.
 * Welle V1.9.108 review fix adds ONE more, in `ConferenceScreen.kt` (no new file): after a FAILED moderation policy call the panel re-reads the
 * room (`getRoom(`) so it shows the stored state, not a local guess -- a one-off recovery read inside an existing action, failures toast
 * through `guarded` and the panel keeps its state. 158 -> 159.
 * Welle V1.9.111 "Dynamische Mailinglisten" adds SIX in three new files plus one existing one (hence 49 -> 52 files): the rule builder's live count (`MailingRuleBuilder.kt`,
 * `previewDynamicRecipients(`, a debounced, stateless dry run whose failure shows its own "Vorschau nicht verfügbar" text -- the accepted shape
 * of `previewEventImport(` above) and the two option loads that fill the builder's committee and tier checkboxes (`listCommittees(`,
 * `listMembershipTiers(`) in `MailingListCreateForm.kt` and `DynamicMailingListRows.kt` (the edit form). A failed option load toasts through
 * `guarded` and the builder simply offers no entries ("Es gibt noch keine aktiven Gremien."): there is no content region to put a loading/error state
 * into. The sixth is `CommunicationScreen.kt`'s re-read of `listMailingLists(` after a saved rule, to rebuild the detail from the stored state (an action
 * follow-up, no screen load). 159 -> 165.
 * Welle V1.9.112 "regelbasierte Gremien" adds SEVEN in one new file plus two existing ones (hence 52 -> 53 files): in the new `CommitteeRuleUi.kt` the
 * option loads of the rule builder (`listCommittees(`, `listMembershipTiers(` -- a failure toasts through `guarded`, the builder then offers no
 * entries), the stateless member count of a rule committee's card (`countCommitteeEligible(`, deliberately WITHOUT an error state like the assembly's
 * N above: a failed count only drops the figure from the sentence) and the impact read in front of a mode switch (`getCommitteeModeChangeImpact(`, a
 * one-shot action step whose failure toasts); in `MailingRuleBuilder.kt` the committee form's live count (`previewCommitteeRule(`, the same debounced,
 * stateless dry run as the mailing one); in `CommitteesScreen.kt` the tier names for the rule sentence (`listMembershipTiers(`) and the count of the
 * rule committee's roster view (`countCommitteeEligible(`). `MeetingsScreen.kt` swaps `countGeneralAssemblyEligible(` for `countCommitteeEligible(`
 * (net zero). 165 -> 172.
 * Welle V1.9.113 "Online-Teilnahme an Veranstaltungen" adds FIVE reads in three fire-and-forget shapes the ledger already accepts: the event form's
 * option loader (`EventOnlineKindSegment.kt`: the selectable encounter spaces and the conferencing availability -- filled into a select that has
 * a usable empty default, no list with a loading/error state; a failure toasts through `guarded`), the member entry of the public join link
 * (`EventGuestJoinScreen.kt`: one `listEvents` that only finds the event id to continue at), the moderator's refreshable list of guests without
 * an account (`EventsScreen.kt`: `listEventGuests`, a button-triggered panel) and the `getRoom` that fetches the room of an event conference
 * after the join (`ConferenceScreen.kt`, an action step of the join). Two new files, hence 53 -> 55 files. 172 -> 177.
 * Welle V1.9.145 "Mitglieder-Finder" adds ONE, in the new `MemberFinderNav.kt` (a new file, hence 55 -> 56 files): the sidebar's navigation probe calls
 * `getState(` once per session to learn whether the instance offers the finder at all. Same accepted shape as the badge reads above: it runs in the background,
 * shows no loading/empty/error state (a failed probe simply leaves the entry out) and must not toast (the server refuses every status but ACTIVE). The screen
 * itself (`MemberFinderScreen.kt`) loads through `dataSection`. 177 -> 178.
 * Welle V1.9.156 "Aufzeichnung in Veranstaltungsräumen" adds THREE reads in two accepted shapes, and one new file (56 -> 57 files): in the new
 * `EventCaptureSection.kt` the event form's box loads its state once (`getEventCaptureState(` for an existing event, `getOrganizationSettings(` for a new one) --
 * the same fire-and-forget option loader as `EventOnlineKindSegment.kt` above: the box stays hidden until the answer is there (a hidden box is the safe default),
 * there is no list with a loading/empty/error state, and a failure toasts through `guarded`; and in `ConferenceScreen.kt` the `getEventCaptureState(` that the
 * entry into an event room asks BEFORE the join (an action step of the join: the answer decides which consent screen is shown). 178 -> 181.
 * Welle V1.9.192 "Gremien und Sitzungen als Tabelle plus Detailseite" adds FOUR reads, all in the accepted fire-and-forget / one-shot shapes: in
 * `CommitteesScreen.kt` the quiet count helper (`loadCommitteeEligibleCount`: `listCommitteeMembers(` for a manual committee, `countCommitteeEligible(` for a
 * derived one -- a table cell shows "..." while it loads and a dash on failure, no loading/error block, no toast) and the detail page's own `listCommittees(`
 * (there is no `getCommittee` RPC; the page shows a plain sentence for an unknown id, the list moved to the table without a read of its own being added or
 * removed); in `MeetingsScreen.kt` the detail page's `listCommittees(` (the committee lookup of the invitation/quorum logic, formerly taken from the list
 * screen). 181 -> 185.
 * Welle V1.9.199 "Reisekosten-Unterlagen" adds ONE read in ONE new file (57 -> 58 files): the Markdown editor of the contact hint
 * (`TravelContactHintEditor.kt`) asks the server for the rendered preview (`previewTravelContactHint(`) -- the same stateless, latest-answer-wins dry run as
 * `previewCommitteeRule(` above: the preview pane shows its own loading/empty/unavailable sentence, no list with a loading/error block. The settings page and
 * the documents section load through `guarded` + `dataErrorState` (state blocks), so they add no read to this ledger.
 * Welle V1.9.206 "Finanz-Einrichtung" adds THREE reads (185 -> 188, same 58 files): `LedgerScreen.kt` loads `getFinanceSetupStatus()` once before the tabs
 * exist (a failure leaves the default tab), and `PaymentGatewaySettingsScreen.kt` reads it for its one-line status and for the pre-check of "aktivieren".
 * The setup tab itself uses `dataErrorState`. The lower bound keeps the scanner honest: a broken regex that suddenly finds much less fails the second assertion.
 * Welle V1.9.220 "Dashboard neu gestalten" adds ONE read in ONE file (58 -> 59 files, 188 -> 189): `DashboardScreen.kt`'s "Nächste Veranstaltung" card asks
 * `listEvents(` once (page of one). The accepted background-badge shape: the card is mounted empty and hidden, a failure or no event shows nothing and
 * never a toast, so there is no loading/empty/error state to present; an answer after the page left is dropped.
 * Welle V1.9.221 "Seite Organisation" adds TWO reads in ONE new file (59 -> 60 files, 189 -> 191): `OrganizationScreen.kt` reads `getOrganizationSettings(` and
 * `getOrganizationTimeZone(` once for the summary lines of its closed sections. The accepted background shape: the lines start empty, a failed read leaves them
 * empty and toasts through `guarded` at most, and the sections below load their own content through `dataSection` when opened.
 * Welle V1.9.223 "Bilder im Sozialen Netzwerk" adds TWO reads in ONE new file (60 -> 61 files, 191 -> 193): `SocialPostImages.kt` asks
 * `listSocialPostPreviews(` once per page of the feed (the first picture and the count per card) and `list(` once per root post in the thread view. The accepted
 * background shape: a failure is swallowed on purpose (a post without a loaded picture is simply a post without a picture, a toast per card would be noise), so
 * there is no loading/empty/error state to present.
 * Welle V1.9.224 "Dashboard zeigt nur Hinweise" adds ONE read in ONE new file (61 -> 62 files, 193 -> 194): `NavCountsPoller.kt` asks `getNavCounts()` once a minute
 * for the "(aktiv/gesamt)" after two sidebar entries. The accepted background-badge shape (same as the approval counters of `Sidebar.kt`): a failure keeps the last
 * figures or shows nothing and never toasts, so there is no loading/error state to present. `DashboardScreen.kt` swaps its `listEvents(` read for
 * `getDashboardSignals(` (net zero); its "Für Sie" block has its own loading line, empty sentence and quiet failure.
 * Welle V1.9.231 splits `CommunicationScreen.kt`: its self-service list read moves into `MailingListsScreen.kt` (now inside a `dataSection`, so a state
 * region), and the `listInbox(` read of the removed "Postfach" is gone (194 -> 192, files unchanged).
 * Welle V1.9.236 "Sitzungsmodus" adds ONE read in ONE new file (62 -> 63 files, 192 -> 193): `ConferenceMeetingRpc.kt` holds the `getConferenceMeetingState(` poll of
 * the Sitzung panel (`ConferenceMeetingPollController`). The accepted background-poll shape (same as the vote panel's `getRoomVotingState`): a failed poll is
 * counted, never shown as an error (a calm "Status wird aktualisiert" line after three misses), so there is no loading/error block to present.
 * Welle V1.9.240 "Protokoll fertigstellen" adds THREE reads in TWO new files (63 -> 65 files, 193 -> 196): `ConferenceProtocolFinalSection.kt` holds the
 * `getMeetingProtocolVersions(` read of the finalising section (it is a supplementary block of the Protokoll tab and of the Sitzung page: when the Sitzung is not
 * visible to the caller or the read fails, the block simply hides itself and an earlier reading stays -- there is no loading/error state to present, and a toast
 * per reload would be noise) and the on-demand `previewMeetingProtocol(` behind "Protokoll fertigstellen ..." (a one-shot, stateless dry run inside
 * `runGuardedAction`, a failure toasts through `guarded`: the accepted shape of the other `preview*` reads); `MyProtocolTasksSection.kt` holds the
 * `getMyProtocolTasks(` read of "Meine Aufgaben aus Protokollen" (the section is mounted hidden and appears only when there are tasks; a person without tasks
 * and a failed read look the same on purpose -- the accepted background shape of the badge reads).
 *
 * Welle V1.9.276 "Heute" (dashboard card) adds ONE read in ONE new file (65 -> 66 files, 196 -> 197): `TodaysAnniversariesCard.kt` holds the
 * `getTodaysAnniversaries(` read of the card "Heute" (BOARD/ADMIN). The card is mounted as an empty, invisible slot and draws only when there is something
 * to say: a failed or refused read, an empty answer and a screen that was left all look the same on purpose (no loading line, no error block, no toast --
 * the accepted background shape of the other supplementary dashboard reads).
 * Welle V1.9.280 "Zustimmung im Raum" adds TWO reads in the (already counted) `ConferenceScreen.kt`: `getEventCaptureState(` once to fetch the consent text when the
 * server asks (a one-shot inside the dialog's flow, a failure toasts through `guarded`) and once to reload it when the text changed under the dialog. Neither has a
 * list or a section to show a loading/empty/error state for. 197 -> 199.
 * Welle V1.9.295 "Laufende Veranstaltungskonferenzen in der Übersicht" adds ONE read in the (already counted) `ConferenceScreen.kt`:
 * `listRunningEventConferences(` next to `listActiveRooms(` inside the lobby's own load. A failure is deliberately silent (an old server has no such
 * route; the room list must still draw), so there is no error block to present. 199 -> 200.
 * Welle V1.9.301 "Politiker-Ansicht umgestalten" adds ONE read in the (already counted) `PoliticianScreen.kt`: `getPoliticianProfile(` re-reads the counts of one
 * card after a rating changed, so the two thumb buttons and the breakdown line update in place instead of rebuilding the whole list (which would drop the
 * focus). It runs inside `runGuardedAction` + `guarded` (a failure toasts); there is no list or section of its own to show a loading/empty/error state for.
 * 200 -> 201.
 * Same Welle, second read in `PoliticianScreen.kt`: `listPoliticians(` in `refreshWeights()` re-reads the list after a rating change to repaint the weight
 * figures of all cards in the background (a failure toasts through `guarded`); it has no section of its own to show a loading/empty/error state for.
 * 201 -> 202.
 * Welle V1.9.304 "Raum-Umfragen" adds ONE read in ONE new file (66 -> 67 files, 202 -> 203): `ConferenceRoomPollController.kt` holds the `getRoomPollState(` poll of the
 * room-poll panel. The accepted background-poll shape (same as the vote panel's `getRoomVotingState` and the Sitzung panel's `getConferenceMeetingState`): a failed
 * poll is counted, never shown as an error (a calm "Status wird aktualisiert" line after three misses), so there is no loading/error block to present. The three
 * writes (`startRoomPoll`, `closeRoomPoll`, `answerRoomPoll`) are not reads.
 * Welle V1.9.304 (B) "Zuschauerseite" adds THREE reads in TWO files (67 -> 69 files, 203 -> 206): `RoomPollViewerController.kt` holds `getRoomPollVersion(` and
 * `getRoomPollState(` (the viewer page's own background poll, the same accepted shape: a failed call backs off and is never shown as an error; every refusal is the one
 * sentence "Zu diesem Raum läuft kein Stream." with "Erneut prüfen"), `ConferenceRoomPollPanel.kt` holds `getRoomPollViewerLink(` (asked once; a refusal hides the
 * leadership's link block silently, there is no list or section to show a loading/empty/error state for).
 *
 * V1.9.307 (external member id) adds ONE read in ONE file (70 files, 207 reads): `MemberExternalIdCard.kt` holds `getExternalMemberIdSettings(` (asked once when the member
 * editor or "Meine Daten" opens; a failed call leaves the card out silently -- there is no list or section to show a loading/empty/error state for, and the rest of the dialog is unaffected).
 *
 * V1.9.320 (auctions in euros) adds FOUR reads in TWO new files and the (already counted) `AuctionScreen.kt` (70 -> 72 files, 207 -> 211 reads):
 * `AuctionCreateListingForm.kt` holds `getAuctionFiatAvailability(` (asked once when the form opens; a failed call leaves the euro choice out silently and the form is
 * the plain LTR form -- nothing the person did failed, there is no section to show a loading/error state for); `AuctionFiatSettlementPanel.kt` holds
 * `getAuctionPaymentDetails(` (asked only on the winner's click inside `runGuardedAction`, a failure toasts through `guarded`; the details are deliberately never
 * loaded ahead or cached); `AuctionScreen.kt` gains two reads in the administrator's switch for euro auctions (`getAuctionSettings(` after each switch, and
 * `getAuctionFiatOperatorDisclaimer(` once on the click that opens the legal notice), both on demand inside `guarded`.
 *
 * V1.9.348 (T5b, auction translation) adds THREE reads, all in the already counted `AuctionScreen.kt` (225 -> 228, files unchanged): `getAuctionInLanguage(` (the
 * linked auction, replacing `getAuction(` when the translation is available) and two `listAuctionsInLanguage(` (the list in the UI language, and the single follow-up
 * request for the cards that said "Übersetzung folgt" -- fire-and-forget and quiet, a failure keeps the original). The list itself keeps its loading/empty/banner
 * handling in `loadAuctions`; the screen is still not migrated onto `dataSection` (ledger, see above).
 *
 * V1.9.351 (T5c, partner auction titles) adds ONE read in `AuctionScreen.kt` (228 -> 229, files unchanged): `listPartnerAuctionHintsInLanguage(`, the translated
 * twin of `listPartnerAuctionHints(` behind the same section states (its single follow-up reload is quiet and keeps the original on failure).
 *
 * V1.9.376 (automatic invitation) adds ONE read in the new `MeetingSeriesMeetingParts.kt` (233 -> 234, files 77 -> 78): the quiet `listMeetingInvitationDispatches(`
 * fetch that only decides whether the line "Automatisch versandt: ..." is shown under a Sitzung; a failure simply leaves the line out (no loading/error state fits).
 *
 * V1.9.378 (consent in e-mail invitations) adds ONE read in the new `InvitationGapDisclosure.kt` (234 -> 235, files 78 -> 79): the quiet
 * `getMeetingInvitationGaps(` fetch behind the additional hint of a Sitzung page; a refusal or failure simply leaves the hint out.
 *
 * V1.9.379 (push) adds THREE reads (235 -> 238): the two of `PushNotificationSection.kt` and the one of `OrganizationPushSettings.kt`, see below.
 *
 * V1.9.382 (group chats, web) adds TWO reads in TWO new files (238 -> 240, files 81 -> 83), measured: one in `GroupChatRpc.kt` (the thin RPC adapter;
 * the screens call it through `guarded` and own their loading in the chat view / list block) and the one-shot `getOrganizationSettings(` of
 * `OrganizationGroupChatSettings.kt` (the switch row; a failure toasts through `guarded` and the row is simply absent).
 */
private const val READ_OUTSIDE_STATE_REGION_MAX = 244

// +1 V1.9.388 (admin access to private data): `listExportsAboutMe(` in the (already counted) `DsgvoRightsScreen.kt` is the one-shot read behind the
// list "Auskünfte durch Administratoren"; a failure toasts through `guarded` and the list simply stays out (nothing the person did failed). 241 -> 242, no new file.

// +1 V1.9.327 (bank payment of the reference-date conversion), in the (already counted) `PriceOracleReferenceDateForm.kt`: `listDonationPaymentCandidates(` is the one-shot
// read behind the member choice (a request counter drops answers of a member that was left meanwhile; a failure toasts through `guarded` and leaves the choice
// "without bank payment"; the select IS its state). 224 -> 225, no new file.

// +2 V1.9.324 (gold price at a reference date): `getOracleConfig(` in the (already counted) `PriceOracleScreen.kt` decides once which conversion form is shown (a failed
// read keeps the ordinary form, the failure toasts through `guarded`), and `previewReferenceRate(` in the new `PriceOracleReferenceDateForm.kt` is the on-demand
// rate check behind the button "Kurs zum Stichtag prüfen" (one-shot inside `guarded`, the card it draws IS its state). 222 -> 224, 75 -> 76 files.

// +1 V1.9.323 (notice version of price offers), in the (already counted) `AuctionOfferUi.kt`: `getAuctionOfferNotice(` is the one-shot read of the notice
// text inside the offer dialog. The dialog IS its state: until the text is there the "send" button stays off, and a failed read replaces the text box by
// the sentence "Der Hinweistext konnte nicht geladen werden ..." (plus the toast of `guarded`), so there is no section of its own with loading/empty/error
// states to present. 221 -> 222, no new file.

// V1.9.373 (meeting series, client) adds ONE file, `MeetingSeriesScreen.kt` (76 -> 77 files), with 7 reads (total now measured at 233). Its reads are one-shot steps around
// a page that is itself held by `detailPage` (which owns loading/empty/error): the committee context (`listCommittees(`, `listCommitteeMembers(`, a failure toasts
// through `guarded` and the page shows its "not found" sentence), the "one running series" probe of the create page (`listMeetingSeries(`), the Sitzungen the series
// created (`listMeetings(`, a supplementary list whose failure leaves the section empty) and a second `listMeetingSeries(` for the committee page. Same accepted shape as `CommitteesScreen.kt`.

// +2 V1.9.322 (auction hints, step c3), both in the (already counted) `AuctionScreen.kt`: `getAuctionFederationAvailability(` (asked once after the list loaded; a
// failed call or "not visible" simply leaves the section out -- nothing the person did failed) and `listPartnerAuctionHints(` (the section's own loading / error with
// "Erneut versuchen" / empty states live in `PartnerAuctionHintsSection`, which has the shape of the carpool hint list). 219 -> 221, no new file.

// +4 V1.9.322 (auction hints, step c2): the availability and the reach of the consent box (`AuctionFederationUi.kt`, both small cached reads that only decide whether
// a box is shown), the landing page's one `resolveAuctionHint(` (its own neutral page is the only state) and the linked card's `getAuction(` in `AuctionScreen.kt`. 215 -> 219.

// +4 V1.9.321 (price offers: list reads on the auction card, its offer panels and the screen)
// +2 V1.9.322: `AuctionFederationUi.kt` and `AuctionHintScreen.kt`. 73 -> 75.
// +1 V1.9.376: `MeetingSeriesMeetingParts.kt` (the quiet dispatch-status fetch). 77 -> 78.
// +1 V1.9.378: `InvitationGapDisclosure.kt` (the quiet gap fetch). 78 -> 79.
// +2 V1.9.379: `PushNotificationSection.kt` (renders nothing at all while push is unavailable and there is no device, a failed read toasts
// through `guarded`) and `OrganizationPushSettings.kt` (the switch is absent without operator configuration; same). 79 -> 81.
// +1 V1.9.387 (preparation notes): `listMeetingPreparationNotes(` in the new `MeetingPreparationNoteSection.kt` (240 -> 241, files 83 -> 84). The note is a
// supplementary block under an agenda item: a failed or refused read renders nothing and shows no toast on purpose (a refusal after a change of roles must not
// reveal that notes exist), so there is no loading/error state to present.
// +3 files V1.9.404: `FiscalYearDialogs.kt` (fresh counts before the request/confirm dialog), `JournalReversalUi.kt` (lock date before the
// reversal dialog) and `FiscalYearDetailScreen.kt` (its read is the load of `detailPage`, which owns loading/empty/error). The two dialog
// prefetches open no dialog when they fail (toast from `guarded`); there is no region to fill. 84 -> 87 files, reads 242 -> 244.
private const val FILES_OUTSIDE_STATE_REGION_MAX = 87

/**
 * A `when` branch that returns a raw German label (`X -> "Geplant"`) shows German in every language: a label goes through
 * `gettext`/`tr`. Measured before W5: 33 such branches (committee types, meeting/resolution/motion/vote statuses). Now 0.
 */
private val RAW_GERMAN_BRANCH = Regex("""^\s*[\w.]+\s*->\s*"[A-ZÄÖÜ]""")

private fun rawGermanBranchFindings(files: List<File>): List<String> =
    files.flatMap { file ->
        file
            .readLines()
            .filterNot { isCommentLine(it) }
            .filter { RAW_GERMAN_BRANCH.containsMatchIn(it) }
            .map { "${file.name}: ${it.trim()}" }
    }

class ClientDataStateTripwireTest :
    FunSpec({
        val files = CLIENT_SOURCES.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

        test("R34 ratchet: read calls in files without any state block only ever go down, and the scanner is not vacuous") {
            val findings = readsOutsideStateRegions(files)
            val total = findings.values.sum()
            println(
                "R34 measured: total=$total files=${findings.size} (limits $READ_OUTSIDE_STATE_REGION_MAX / $FILES_OUTSIDE_STATE_REGION_MAX)",
            )
            (total <= READ_OUTSIDE_STATE_REGION_MAX) shouldBe true
            (total >= READ_OUTSIDE_STATE_REGION_MAX - 5) shouldBe true
            (findings.size <= FILES_OUTSIDE_STATE_REGION_MAX) shouldBe true
            (findings.size >= FILES_OUTSIDE_STATE_REGION_MAX - 3) shouldBe true
        }

        test("no when branch returns a raw German label (must go through gettext/tr), and the detector sees one") {
            rawGermanBranchFindings(files) shouldBe emptyList()
            RAW_GERMAN_BRANCH.containsMatchIn("        MeetingStatus.PLANNED -> \"Geplant\"") shouldBe true
            RAW_GERMAN_BRANCH.containsMatchIn("        MeetingStatus.PLANNED -> gettext(\"Geplant\")") shouldBe false
            RAW_GERMAN_BRANCH.containsMatchIn("        Kind.LIVE -> \"rtmp://example\"") shouldBe false
        }

        test("the migrated W5 screens use a state block, the detector sees a read call and a state block, and skips comments") {
            listOf("PostalMailScreen.kt", "EventRoomsScreen.kt", "CateringScreen.kt", "MyVolunteerShiftsScreen.kt", "LtrLedgerScreen.kt")
                .forEach { name -> (name in readsOutsideStateRegions(files)) shouldBe false }
            READ_CALL.containsMatchIn("    guarded { rpcService<IEventService>().listEvents(q) }") shouldBe true
            READ_CALL.containsMatchIn("    rpcService<IEventService>()\n        .getEvent(id)") shouldBe true
            READ_CALL.containsMatchIn("    rpcService<IEventService>().createEvent(input)") shouldBe false
            STATE_BLOCK.containsMatchIn("    root.dataSection<List<X>>(") shouldBe true
            isCommentLine("    // rpcService<IEventService>().listEvents(q)") shouldBe true
        }
    })
