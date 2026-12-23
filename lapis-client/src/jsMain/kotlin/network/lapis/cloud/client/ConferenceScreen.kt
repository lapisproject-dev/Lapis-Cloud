package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.Display
import io.kvision.core.Widget
import io.kvision.form.check.checkBox
import io.kvision.form.select.Select
import io.kvision.form.select.select
import io.kvision.form.text.Text
import io.kvision.form.text.text
import io.kvision.form.text.textArea
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.span
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.VPanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import io.kvision.utils.perc
import kotlinx.browser.document
import kotlinx.browser.localStorage
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import network.lapis.cloud.client.livekit.ConferenceConnectFailure
import network.lapis.cloud.client.livekit.ConferenceDeviceFailure
import network.lapis.cloud.client.livekit.ConferenceDeviceKind
import network.lapis.cloud.client.livekit.ConferenceModerationSignal
import network.lapis.cloud.client.livekit.ConferenceReactionReceiveGuard
import network.lapis.cloud.client.livekit.ConferenceReactionSendThrottle
import network.lapis.cloud.client.livekit.DeviceEnumeration
import network.lapis.cloud.client.livekit.DisconnectCause
import network.lapis.cloud.client.livekit.HandAnnouncementThrottle
import network.lapis.cloud.client.livekit.LiveKitRoomSession
import network.lapis.cloud.client.livekit.LocalVideoTrack
import network.lapis.cloud.client.livekit.Track
import network.lapis.cloud.client.livekit.TrackPublication
import network.lapis.cloud.client.livekit.requestRemoteVideoQuality
import network.lapis.cloud.client.maplibre.ResizeObserver
import network.lapis.cloud.shared.conference.CONFERENCE_TILE_ASPECT
import network.lapis.cloud.shared.conference.ConferenceViewLayout
import network.lapis.cloud.shared.conference.computeConferenceTileGrid
import network.lapis.cloud.shared.conference.conferenceFilmstripTileHeight
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ConferenceBreakoutAssignmentDto
import network.lapis.cloud.shared.domain.ConferenceBreakoutAssignmentInput
import network.lapis.cloud.shared.domain.ConferenceBreakoutPlanInput
import network.lapis.cloud.shared.domain.ConferenceBreakoutRoomDto
import network.lapis.cloud.shared.domain.ConferenceBroadcastView
import network.lapis.cloud.shared.domain.ConferenceChatMessage
import network.lapis.cloud.shared.domain.ConferenceEventCaptureState
import network.lapis.cloud.shared.domain.ConferenceGuestConsentAcknowledgmentInput
import network.lapis.cloud.shared.domain.ConferenceGuestConsentDisclaimerDto
import network.lapis.cloud.shared.domain.ConferenceGuestJoinInfoDto
import network.lapis.cloud.shared.domain.ConferenceJoinTokenDto
import network.lapis.cloud.shared.domain.ConferenceMeetingStateDto
import network.lapis.cloud.shared.domain.ConferenceReaction
import network.lapis.cloud.shared.domain.ConferenceRecordingDto
import network.lapis.cloud.shared.domain.ConferenceRecordingLayout
import network.lapis.cloud.shared.domain.ConferenceRecordingListQuery
import network.lapis.cloud.shared.domain.ConferenceRecordingStatus
import network.lapis.cloud.shared.domain.ConferenceRole
import network.lapis.cloud.shared.domain.ConferenceRoomDto
import network.lapis.cloud.shared.domain.ConferenceRoomInput
import network.lapis.cloud.shared.domain.ConferenceStreamBroadcastInput
import network.lapis.cloud.shared.domain.ConferenceStreamDto
import network.lapis.cloud.shared.domain.ConferenceStreamKeyKind
import network.lapis.cloud.shared.domain.ConferenceStreamLatencyMode
import network.lapis.cloud.shared.domain.ConferenceStreamLayout
import network.lapis.cloud.shared.domain.ConferenceStreamPauseReason
import network.lapis.cloud.shared.domain.ConferenceStreamStatus
import network.lapis.cloud.shared.domain.ConferenceStreamTargetDto
import network.lapis.cloud.shared.domain.ConferenceStreamTargetStatus
import network.lapis.cloud.shared.domain.DocumentAccessLevel
import network.lapis.cloud.shared.domain.EventCaptureAcknowledgmentInput
import network.lapis.cloud.shared.domain.EventCaptureLiveDto
import network.lapis.cloud.shared.domain.EventConferenceParticipation
import network.lapis.cloud.shared.domain.EventGuestNotice
import network.lapis.cloud.shared.domain.EventGuestNoticeCapture
import network.lapis.cloud.shared.domain.EventOnlineJoinResultDto
import network.lapis.cloud.shared.domain.EventOnlineOutcome
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingSessionPhase
import network.lapis.cloud.shared.domain.MeetingSessionRole
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.RoomBallotStatus
import network.lapis.cloud.shared.domain.RoomPauseScope
import network.lapis.cloud.shared.domain.RunningEventConferenceDto
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.domain.toRecordingLayout
import network.lapis.cloud.shared.rpc.ConferenceRecordingAlreadyActiveException
import network.lapis.cloud.shared.rpc.ConferenceStreamBroadcastKeyMissingException
import network.lapis.cloud.shared.rpc.ConferenceStreamViewerUrlRejectedException
import network.lapis.cloud.shared.rpc.EventCaptureNoticeOutdatedException
import network.lapis.cloud.shared.rpc.EventCaptureNoticeRequiredException
import network.lapis.cloud.shared.rpc.EventRoomCaptureBlockedByAdminException
import network.lapis.cloud.shared.rpc.EventRoomCaptureBlockedByOrganizerException
import network.lapis.cloud.shared.rpc.EventRoomCaptureConsentMissingException
import network.lapis.cloud.shared.rpc.IConferenceBackgroundService
import network.lapis.cloud.shared.rpc.IConferenceBreakoutService
import network.lapis.cloud.shared.rpc.IConferenceHandService
import network.lapis.cloud.shared.rpc.IConferenceModerationService
import network.lapis.cloud.shared.rpc.IConferenceNotesService
import network.lapis.cloud.shared.rpc.IConferenceRecordingService
import network.lapis.cloud.shared.rpc.IConferenceService
import network.lapis.cloud.shared.rpc.IConferenceStreamingService
import network.lapis.cloud.shared.rpc.IConferenceTimerService
import network.lapis.cloud.shared.rpc.IConferenceWhiteboardService
import network.lapis.cloud.shared.rpc.IEventService
import network.lapis.cloud.shared.rpc.IGovernanceService
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLVideoElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.get
import org.w3c.dom.set
import org.w3c.files.File
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * V1.0 Videokonferenzen (Kleinsitzung), Wave 1 -- LiveKit-backed room list, plain create-room form,
 * and the real, working in-call view: a responsive CSS-grid video tile grid (name badge + inferred
 * mic/camera state per tile, a dedicated full-width stage for a `screen_share`-sourced track), a
 * persistent control bar (Mikrofon/Kamera/Bildschirm teilen/Chat/Verlassen), a collapsible chat side
 * panel, a live participant roster, and moderator-only "Für alle beenden"/"Entfernen" actions. See
 * [IConferenceService] class KDoc for the full role/gating model this screen surfaces, and
 * `network.lapis.cloud.client.livekit.LiveKitRoomSession` for the LiveKit interop this screen drives.
 *
 * **Still open from the Wave 1 design review** (root `CLAUDE.md` "UI/UX-Design-Team", decisions
 * D1-D11) -- D1/D3/D10 are CLOSED as of Wave 4 "Politur" below; the ONE item still open is D2's
 * first-class camera/microphone permission interstitial (device errors still surface as a plain
 * `guarded {}` toast, see [enterCall]) -- deferred again, not in this wave's scope.
 *
 * **Per-tile mic/camera state is an honest approximation, not an exact LiveKit mute signal**: this
 * step infers "muted"/"camera off" purely from whether a subscribed audio/video track currently
 * exists for that identity ([ConferenceTileEntry.hasMic]/[ConferenceTileEntry.hasCamera], updated
 * from [LiveKitRoomSession]'s `onRemoteTrack`/`onRemoteTrackGone` callbacks) -- LiveKit's own
 * `TrackMuted`/`TrackUnmuted` events (which fire without unpublishing) are not wired into this
 * screen's [LiveKitRoomSession] callback surface. A participant who published-then-muted their mic
 * (rather than unpublishing) will still show as "Mikro an" here until a later step adds those events.
 * The LOCAL tile is exact, not an approximation -- its mic/camera badges are driven directly from the
 * `micEnabled`/`cameraEnabled` toggle state this screen itself owns.
 *
 * **Route/nav posture**: [Routes.CONFERENCE] uses `requireAuth`, not `requireRole` -- every method a
 * plain member needs to *reach* this screen at all ([IConferenceService.getAvailability]/
 * [IConferenceService.listActiveRooms]/[IConferenceService.createRoom]/[IConferenceService.joinRoom])
 * only calls `resolveCurrentMember(call)` + `requireActiveMembership` server-side, no `requireRole` --
 * same posture as [Routes.LTR_LEDGER]/[Routes.CROWDFUNDING]/[Routes.AUCTION]/[Routes.POLITICIANS], NOT
 * the Accounting UI wave's route-level `requireRole`. The narrower moderator-or-BOARD/ADMIN tier
 * ([IConferenceService.endRoom]/[IConferenceService.removeParticipant]) is gated inside this screen as
 * `canModerate`, exactly like those routes' own in-screen `canTreasury`/`canBoard`/`canAdmin` splits --
 * see [Routes.CONFERENCE] KDoc. This is a UX nicety on top of the server's real authority (the server
 * re-checks both calls independently) -- the same posture `DocumentsScreen.canManage` already
 * documents for its own domain.
 *
 * **The `getAvailability` gate**: unlike [IAuctionService.listAuctions] (which signals "disabled" via
 * a thrown [ConflictException] this screen would need to special-case, see `AuctionScreen.kt`'s own
 * file KDoc), [IConferenceService.getAvailability] never throws -- it is the ONE call this screen
 * makes outside a room, and an `enabled == false` result renders an explicit German notice panel in
 * place of the whole lobby ([renderDisabledPanel]), never a toast and never a failing call.
 *
 * **Chat's trust boundary is enforced entirely by [LiveKitRoomSession]**, not here -- by the time
 * [renderConferenceScreen] receives an inbound chat message via its `onChat` callback, the sender
 * identity already came from LiveKit's own SDK-verified `RemoteParticipant.identity`/`.name`, never
 * from the untrusted payload (see [ConferenceChatMessage] KDoc and `LiveKitRoomSession` KDoc "Chat
 * trust boundary"). Messages are rendered via KVision's default escaped `content` (never `rich =
 * true`), same posture every other screen in this app already takes.
 *
 * **V1.4.23 Videokonferenz-Hintergrundeffekte** (Weichzeichnen + sechs Bilder, rein clientseitig): eine
 * eingeklappte Zeile im "Mehr"-Blatt (`ConferenceBackgroundSection`, Jobs-K1) statt eines zweiten Einstiegs
 * am Kamera-Knopf; der Zustand steht im Knopftext (Tesler). Kachel = Bild UND Wort (Norman-K5), Fokus per
 * Roving-Tabindex. Nichtunterstützung wird erklärt, nie ausgeblendet (K4). Ein Fehlschlag lässt die Kamera
 * OHNE Effekt weiterlaufen, `desired` und der `localStorage`-Wert bleiben erhalten, höchstens ein
 * automatischer Versuch pro Sitzung (Zhuo/Jobs-K6). Verarbeitung findet nur im Browser statt; WASM, Modell und
 * Bilder kommen vom eigenen Server (`ConferenceBackgroundController`, `docs/architecture/video-background-effects.adoc`).
 *
 * **Cleanup**: [Room.addAfterDestroyHook]/`window.addEventListener("beforeunload", ...)` are the ONLY
 * two hooks this codebase has for "the user is leaving this screen/tab" -- `Routing.kt`'s `show()`
 * just calls `pageContainer.removeAll()`, with no unmount callback of its own (see that file's KDoc).
 * Without one of these, the camera/microphone stay active after navigating away. The `beforeunload`
 * listener is explicitly removed again inside the destroy hook so repeated visits to this screen in
 * one page session don't accumulate stale listeners.
 *
 * ## V1.0 Videokonferenzen (Kleinsitzung), Wave 2 "Aufzeichnung" -- recording UI
 *
 * This step ran the mandatory UI/UX-Design-Team review (root `CLAUDE.md` "UI/UX-Design-Team")
 * BEFORE writing any code -- see the wave's own design-review document for the full discussion.
 * Load-bearing decisions (D-numbers match that review):
 *
 * - **D1/D2 -- the persistent recording badge is driven by [network.lapis.cloud.client.livekit.LiveKitRoomSession]'s
 *   `onRecordingStatusChanged` callback, i.e. by LiveKit's OWN [network.lapis.cloud.client.livekit.Room.isRecording],
 *   never by polling [IConferenceRecordingService].** Server-authoritative, pushed instantly to every
 *   connected client, correct for late joiners (D4), unspoofable by a participant. Rendered via the
 *   shared [statusBadge] grammar (`text-bg-danger` pill) -- chrome-level (built right after the
 *   moderator row, before the screen-share stage / video grid), so a layout-mode switch can never
 *   make it disappear.
 * - **D3/D4 -- the one-time notice banner** ("Diese Besprechung wird ab jetzt aufgezeichnet.") fires
 *   on the SAME `onRecordingStatusChanged` signal, both on a live `false -> true` transition AND on
 *   the synchronous late-joiner seed [network.lapis.cloud.client.livekit.LiveKitRoomSession] performs
 *   right after `connect()` resolves (see that class's KDoc "Recording signal"). Non-blocking,
 *   dual-action ("Verstanden" / "Besprechung verlassen", no auto-fade, no silent timeout) --
 *   deliberately NOT a click-gate modal, which would hide the speaker's video at the exact moment
 *   recording starts. "Besprechung verlassen" delegates to the real leave button's own DOM element
 *   (`leaveButton.getElement()?.click()`) rather than duplicating the leave flow, so there is exactly
 *   ONE place that implements "leave this call".
 * - **D5 -- no audit trail of "Verstanden".** Explicitly not logged (see design review D5
 *   rationale) -- the persistent badge is what establishes notice was structurally available.
 * - **D6 -- control placement/weight.** "Aufzeichnung starten"/"-beenden" lives in the SAME
 *   moderator row as "Für alle beenden" (never the personal Mikrofon/Kamera/Bildschirm/Chat/Verlassen
 *   bar, per Wave 1's own D5/D6 Tesler precedent), styled [ButtonStyle.WARNING] -- one step less
 *   alarming than "Für alle beenden"'s [ButtonStyle.OUTLINEDANGER], because starting a recording is
 *   *disclosive*, not *destructive*.
 * - **D7/D8 -- confirm dialogs.** [startRecordingConfirmDialog] matches the literal
 *   `PostalMailScreen.postalDispatchConfirmDialog` bar: named primary button ("Aufzeichnung jetzt
 *   starten", never "OK"), states irreversibility AND immediate room-wide visibility, and the
 *   [DocumentAccessLevel] select carries an explanatory line making the BOARD_ONLY default's
 *   consequence concrete. [stopRecordingConfirmDialog] is real but lighter, matching
 *   `removeParticipantConfirmDialog`'s "no danger-red body text, still a genuine confirm step" tier.
 * - **D9 -- the Lobby's "Aufzeichnungen" section** is built entirely in `ConferenceRecordingsPanel.kt`,
 *   wired into [renderLobby] -- recordings OUTLIVE their room, so they must stay reachable long after
 *   the room itself is gone. See that file's own KDoc for D9/D11/D12/D13.
 * - **D10 -- status copy**: [conferenceRecordingStatusLabel] is the ONE place this mapping exists;
 *   both this file and `ConferenceRecordingsPanel.kt` call it, never hand-write the German text.
 * - **D14 -- availability gating is invisible, not disabled-and-confusing.** [refreshRecordingState]
 *   (inside [enterCall]) hides the moderator's recording button entirely when
 *   [IConferenceRecordingService.getRecordingAvailability] reports `enabled=false`, rather than
 *   showing a disabled dead button. The SAME gate is why this screen never calls
 *   `getActiveRecording`/`listRecordings` before checking availability first -- both throw
 *   [network.lapis.cloud.shared.rpc.ConflictException] when recording is unconfigured (see
 *   `ConferenceRecordingService.requireRecordingEnabled` server-side), which `guarded {}` would
 *   otherwise surface as a spurious toast on every Lobby load / every call entry.
 * - **D15 -- terminology lock**: "Aufzeichnung" everywhere (badge, banner, dialogs, Lobby section) --
 *   never "Aufnahme", never "Recording".
 * - **D16 -- accessibility**: the notice banner's real DOM element gets `role="alert"` (implicit
 *   `aria-live="assertive"`) via `addAfterInsertHook`, so a screen-reader user is told recording has
 *   started with the same immediacy as a sighted user sees the banner appear.
 *
 * **D11's partial-composition flag is a KNOWN, NOT-YET-CLOSED gap carried over from this wave's
 * storage/poller step** -- [ConferenceRecordingDto] has no `composedFromPartialTracks`-shaped field
 * as of this step, so a recording composed "from the survivors" after an egress timeout renders with
 * the identical "Bereit" badge as a clean one. This step's file list is client-UI-only and does not
 * touch the shared DTO/server poller; flagged here (per the design review's own D11 must-fix, Jobs'
 * final verdict) rather than silently worked around, so a later step closes it deliberately instead
 * of it being rediscovered as a surprise.
 *
 * **`document.title` prefix**: [conferenceRecordingDocumentTitle] prepends "● " while
 * `onRecordingStatusChanged` reports `true`, restored via the ORIGINAL title captured once at the
 * very top of [enterCall] (`baseDocumentTitle`) -- both on a live stop transition AND, explicitly, on
 * every path back to the Lobby ([returnToLobby]'s `originalTitle` parameter), since disconnecting
 * does not reliably fire a final `RecordingStatusChanged(false)` push.
 *
 * ## V1.0 Videokonferenzen (Kleinsitzung), Wave 3 "Externes Streaming" -- streaming UI + the Wave 2
 * badge fix
 *
 * Ran the mandatory UI/UX-Design-Team review (root `CLAUDE.md`) before writing code, same as Wave 2
 * -- see that wave's own review document, decisions D1-D14, Jobs' conditional-go verdict. Load-bearing
 * decisions:
 *
 * - **D8, launch-blocking -- the Wave 2 badge was LYING.** Live-verified finding: LiveKit sets
 *   `Room.isRecording` (the flag [onRecordingStatusChanged] mirrors) to `true` for ANY active egress,
 *   including a STREAMING-only one with no recording at all. The pre-Wave-3 badge trusted that raw
 *   boolean directly, so starting a stream alone would have shown a false "Aufzeichnung läuft" on
 *   every participant's screen -- a DSGVO-relevant false statement in exactly the surface Wave 2 built
 *   for legal transparency. **The fix**: [onRecordingStatusChanged] is now used PURELY as an instant
 *   REFRESH TRIGGER (see [onMediaStatusPush]) -- the badge itself always renders from SERVER state
 *   ([IConferenceRecordingService.getActiveRecording] + [IConferenceStreamingService.getActiveStream],
 *   via [refreshRecordingState]/[refreshStreamState]), never from the pushed boolean. See
 *   [conferenceStatusBadgeRows]/[conferenceMediaDocumentTitle].
 * - **D3 -- recording and streaming render as DISTINCT badge rows, never merged.** Merging "3
 *   Plattformen live" into one line with the recording badge would lose exactly the information (which
 *   platforms) the concept note's transparency requirement demands. [conferenceStatusBadgeRows]
 *   returns 0-2 rows; both render simultaneously, stacked, when both are active. Distinct glyphs
 *   ("●" recording, "◆" streaming) so the distinction does not rely on red-vs-red alone.
 * - **D5, must-mock-before-code -- recording and streaming controls are SEPARATE controls**
 *   (V1.9.66: two toggles of the moderation group in the bottom bar, no longer rows with sub-headers),
 *   never a shared control or dropdown -- see `conferenceModerationGroup` (ConferenceControlBar.kt). Every confirm dialog restates the noun
 *   it acts on ("Stream **beenden**?", never a bare "Wirklich beenden?") -- see
 *   [pauseStreamConfirmDialog]/[resumeStreamConfirmDialog]/[stopStreamConfirmDialog]. "Für alle
 *   beenden" (ending the whole meeting) is the last control of the same group (V1.9.66), never next
 *   to "Verlassen" (the panel group and the dividers always sit between them).
 * - **D2 -- no re-typing on the start-stream dialog.** [startStreamDialog]'s destination checklist
 *   doubles as the confirm surface itself: a live summary line ([conferenceStreamStartSummary]) names
 *   the SELECTED destinations by LABEL (never url/key) and restates irrevocability in plain German as
 *   the selection changes, and the primary button reads "Jetzt live gehen" -- never "OK"/"Bestätigen".
 * - **The mandatory secret-ballot Hinweis** ([CONFERENCE_STREAM_SECRET_BALLOT_HINWEIS]) is static,
 *   unconditional text in [startStreamDialog] -- no UI copy anywhere claims automatic pause protection
 *   exists, per [IConferenceStreamingService] KDoc "No automatic stream pause during secret ballots".
 * - **D7 -- honest per-destination status, never a binary "streaming: yes".**
 *   [ConferenceStreamTargetStatusDto.status] renders as three distinct states via
 *   [conferenceStreamTargetStatusLabel] ("Verbindung wird hergestellt…"/"Live"/"Beendet"/
 *   "Fehlgeschlagen"), one row per destination ([updateStreamTargetsPanel]) -- a partial failure (one
 *   of three platforms down) stays visible instead of being averaged into one aggregate signal.
 *   [pollInFlightStreamStatus] re-polls [IConferenceStreamingService.getActiveStream] while any target
 *   is still `PENDING` (the real ~12s async LiveKit-connect window, live-verified, see
 *   [IConferenceStreamingService.startStream] KDoc), or the top-level status is `STARTING`/`STOPPING`
 *   -- see [conferenceStreamNeedsPoll].
 * - **D6 -- pause is honestly stop+restart, never implied seamless.** [pauseStreamConfirmDialog]'s
 *   copy states plainly that the platform sees an interruption and may end the broadcast; resume shows
 *   a real button-disabled "in flight" state while the new egress connects (rule 2, double-submit
 *   protection), never a silent instant jump back to "Live-Stream läuft".
 * - **D11 -- unconfigured is invisible, not disabled.** [refreshStreamState] hides
 *   the stream toggle (`ConferenceModerationGroup.setStreamingAvailable`) entirely when [IConferenceStreamingService.getStreamingAvailability]
 *   reports `enabled=false`, and never calls [IConferenceStreamingService.getActiveStream]/
 *   `.listStreamTargets` before that check (both throw `ConflictException` when streaming is
 *   unconfigured) -- exactly Wave 2's own `refreshRecordingState`/D14 posture, independently applied.
 * - **Terminology lock**: "Live-Stream"/"Stream-Ziel"/"Stream-Schlüssel" everywhere, matching
 *   [IConferenceStreamingService]'s own vocabulary -- never "Broadcast", never "Übertragung" as a
 *   button label (only as body prose).
 *
 * Credential material (`rtmpUrl`, the stream key) never appears anywhere in this file --
 * [ConferenceStreamTargetDto] (the ONLY destination shape this screen ever receives, via
 * [IConferenceStreamingService.listStreamTargets]) carries no such fields at all; see
 * `ConferenceStreamDestinationsScreen.kt` for the ADMIN-only credential CRUD surface, which is a
 * completely separate screen/route.
 *
 * ## V1.0 Videokonferenzen (Kleinsitzung), Wave 4 "Politur" -- closes D1/D3/D10 from the Wave 1
 * design review
 *
 * Closes three items deliberately deferred during Wave 1's mandatory UI/UX-Design-Team review (root
 * `CLAUDE.md`), per that wave's own review document conditional-go verdict:
 *
 * - **D1 -- single-button "Besprechung jetzt starten".** [renderLobby] no longer asks for a title
 *   up front -- [conferenceDefaultRoomTitle] generates a sensible German date/time default
 *   (`"Besprechung vom DD.MM.YYYY, HH:MM"`), the single button chains `createRoom` -> `joinRoom` ->
 *   [enterCall] in one click, and a moderator-only inline "Bearbeiten" affordance in the in-call
 *   header (not a modal -- renaming is trivially reversible, unlike every OTHER `Modal(...)` in this
 *   file) lets the title be fixed up afterward via the new
 *   [network.lapis.cloud.shared.rpc.IConferenceService.renameRoom] RPC. `baseDocumentTitle` (captured
 *   once at the top of [enterCall]) had to become a `var` so a mid-call rename immediately propagates
 *   into the "● "-prefixed backgrounded-tab title [updateStatusBadgesAndTitle] renders.
 * - **D3 -- the tile area is laid out by the view logic (V1.9.115 replaced the speaking-priority reflow above 12 participants).**
 *   `computeConferenceViewLayout` (`lapis-shared`, pure) decides who is where for the four views (gallery with pages, speaker large,
 *   pinned, screen share large); the DOM side (`applyConferenceGridReflow` inside [enterCall], containers of [ConferenceViewStage]) re-parents
 *   the EXISTING tile elements between containers built ONCE (same "grab once, mutate forever" raw-DOM discipline this file already
 *   documents for `gridElement`) -- never recreated (V1.4.19: should a re-render replace the container itself, the insert hook adopts the
 *   old containers in the same task via [conferenceAdoptChildren], and the `resumeStalledVideos` watchdog resumes any `<video>` the browser
 *   paused meanwhile -- see [conferenceVideoNeedsResume]). **Reflow cadence is deliberately decoupled from raw
 *   `RoomEvent.ActiveSpeakersChanged` pushes**: those pushes only update the `lastSpokeAtMs` timestamp map, the mark and the smoothing
 *   state; the periodic ~2s sweep, a 250 ms beat that runs only while somebody speaks in a speaker view, joins/leaves and user choices
 *   are what call the reflow -- LiveKit's speaker-change events fire on sub-second speaking-level transitions and the smoothing (800 ms
 *   claim, 2 s dwell) exists exactly so that the large tile does not strobe.
 * - **D10 -- named connection-state machine.** [ConferenceConnectionState] (`Disconnected`/
 *   `Connecting`/`Connected`/`Reconnecting`/`Failed`/`Ended`) replaces the Wave 1-3 ad-hoc `leftCall`
 *   boolean entirely (zero remaining references) -- [conferenceConnectionReduce] is the ONE place a
 *   transition happens, unlisted (state, event) pairs are ignored (return the same state) rather than
 *   throwing, and `Ended` is terminal. `renderConnectionState` (inside [enterCall]) is what makes this
 *   an ACTUALLY UI-driving state machine, not just an internal label: it disables
 *   `micButton`/`cameraButton`/`screenShareButton`/the chat composer's send button while not `Connected`, and shows a
 *   calm, non-alarming "Verbindung unterbrochen -- wird automatisch neu verbunden …" status line while
 *   `Reconnecting` (LiveKit's own `RoomEvent.Reconnecting`/`.Reconnected`, now wired into
 *   `LiveKitRoomSession`). **Security-relevant**: a forcibly-terminated/kicked session (server-side
 *   `endRoom`/`removeParticipant`) reaches `Ended` from BOTH `Connected` and `Reconnecting` via the
 *   same `onDisconnected -> DisconnectedSignal` path Wave 1-3 already had -- there is no reachable
 *   state where the UI still shows "connected" after the server has actually closed the room.
 *
 * ## V1.0 Videokonferenzen (Kleinsitzung), Wave 5 "Föderations-Gastbeitritt" -- federated guest join
 *
 * Load-bearing decisions (D-numbers match the Wave 5 design review):
 *
 * - **D1/D2/D3 -- moderator "Gastzugang:" row, its own spatially separate control group** (never a
 *   checkbox -- no precedent in this client for a checkbox that fires a server mutation, and it
 *   would force an optimistic-UI violation this file's own rule forbids). Built UNCONDITIONALLY in
 *   [enterCall] (not `if (canModerate)`, unlike the recording/streaming rows) -- the status badge
 *   ("Gäste und Freunde zugelassen"/"Nur Mitglieder") is visible to EVERY participant, only the toggle/invite
 *   buttons are moderator-gated.
 * - **D4 -- no creation-time toggle.** [network.lapis.cloud.shared.domain.ConferenceRoomInput
 *   .allowFederationGuests] stays in the DTO for API completeness/tests; the client never sets it
 *   at [renderLobby]'s single-button creation flow (Wave 4 D1 deliberately deleted the lobby
 *   creation form). Guest access is always enabled from INSIDE a running room.
 * - **D5 -- lobby room cards show `"Gastzugang offen"`** ([renderRoomCard]) so an ACTIVE member can
 *   see outsiders may be present before joining, same vocabulary as the in-call D3 badge.
 * - **D6 -- guest entry via a plain room-id field** ([renderGuestLobby]), client-side UUID-shape
 *   validated ([Validation.looksLikeRoomId]) before any RPC fires. The moderator's own "Einladung
 *   kopieren" affordance ([conferenceInviteText]) is the out-of-band invite path -- no
 *   `#/conference/:roomId` deep link, see [Routes.CONFERENCE] KDoc.
 * - **D7-D10/D17 -- the two-layer consent modal** ([conferenceGuestConsentModal]): layer 1
 *   (org line + [network.lapis.cloud.shared.domain.ConferenceGuestConsentDisclaimerDto.headline]/
 *   `.keyPoints`, `role="note"`) above the fold, layer 2 (`.text`) in an always-visible,
 *   `tabindex="0"` scroll box beneath it. `version`/`sha256` are read from the JUST-fetched DTO,
 *   never hardcoded, resent verbatim via [conferenceGuestConsentInputOf].
 * - **D11 -- roster guest badge BEFORE the name**, matching the navbar's own `GuestBadge.kt` call
 *   site (`App.kt`) -- the name div carries `flex-grow-1`, so a badge appended after it would be
 *   flung to the right edge, detached from the name it qualifies. See [refreshRoster].
 * - **D12 -- tile guest marker is a DEDICATED top-left pill** (`ConferenceTileEntry.guestBadgeEl`),
 *   never a text suffix on [conferenceTileLabel] -- the tile's own ellipsis-truncated name badge
 *   would eat a `" · Gast"` suffix first for exactly the federated guests whose display name comes
 *   from a foreign server's unclamped claim.
 * - **D14 -- a guest can see WHO the moderator is.** [renderGuestLobby] synthesizes a local
 *   [ConferenceRoomDto] from [network.lapis.cloud.shared.domain.ConferenceGuestJoinInfoDto]'s real
 *   `createdByMemberId`/`createdByDisplayName` (never a blanked-out placeholder) -- `canModerate`
 *   still structurally evaluates `false` for the guest ([conferenceIsModerator] compares the
 *   CALLER's own id, which a GUEST or FRIEND can never equal since `createRoom` is ACTIVE-only), so no
 *   moderator affordance leaks.
 * - **D16 -- revoking guest access asks first.** [confirmDialog] warns that already-connected
 *   guests will be disconnected immediately before the moderator confirms (Norman: visible system
 *   status) -- see the "Gastzugang beenden" click handler in [enterCall].
 *
 * **V1.5.1 Mobile App -- [renderConferenceScreen]'s `autoJoinRoomId` parameter**: the additive
 * `#/conference/:roomId` deep link (`Routing.kt`'s `Routes.CONFERENCE_ROOM`), used by the WebView
 * session-bridge flow the `Lapis-Cloud-Mobile` app's join button navigates to (see that repo's
 * `docs/webview-join-flow.adoc`). `null` for the plain `#/conference` route (unchanged behaviour:
 * shows the room list, no auto-join). When set, [renderLobby] triggers the SAME
 * join-then-`enterCall` click handler [renderRoomCard]'s "Beitreten" button already uses, once
 * [IConferenceService.listActiveRooms] confirms a room with that id exists -- no new RPC call
 * path, purely an automated click on the existing one. If the room is not in that list (already
 * ended, or simply not found), the screen falls back to showing the normal room list with no
 * error dialog -- the room just isn't there for this member anymore.
 */
fun renderConferenceScreen(
    container: SimplePanel,
    autoJoinRoomId: String? = null,
    // V1.9.113 -- `#/conference-event/:eventId`: take part online in an EVENT's conference (the room is created on the first join and is
    // never in the room list). `null` for every other route. See [joinEventAndEnterCall].
    autoJoinEventId: String? = null,
) {
    // V1.9.70: the call lives in the conference dock, not in this screen. This screen is only ONE view on it: it shows the call view (the
    // dock's call panel) while it is mounted and hides it again when it goes -- leaving the route never ends the call.
    ConferenceDock.prepareForRoute()
    val screenToken = Any()
    val fromBar = ConferenceDock.consumeFocusFromBar()
    val setActiveSession: (LiveKitRoomSession?) -> Unit = { ConferenceDock.activeSession = it }

    // V1.9.69: ONE guard for the whole dock, threaded through every `enterCall` -- creating it inside `enterCall` would reset it on every
    // recursion and make it useless. Bounds the AUTOMATIC re-join after a disconnect (3 in 60 s).
    val rejoinGuard = ConferenceDock.rejoinGuard

    val root =
        container.conferenceScreenRoot {
            // Only the view goes away: the call keeps running (mic, camera, audio, chat, votes). The mini bar takes over.
            ConferenceLobbyPort.clear(screenToken)
            ConferenceDock.detachView(screenToken)
        }
    val header = root.pageHeader(tr("Videokonferenz"), intro = PageIntros.forRoute(Routes.CONFERENCE))
    // Recordings fill the disk: the free-space bar for an administrator, right under the title.
    root.storageSpaceSlot()
    val statusLine = root.div(tr("Wird geladen …")) { addCssClasses("text-muted small") }
    val lobbyPanel = root.vPanel(spacing = 10)
    val callPanel = ConferenceDock.callPanel
    val lobbyReturn = ConferenceLobbyReturn()
    val callRunning = ConferenceDock.state !is DockState.Idle
    // A deep link opened while a call already runs must never auto-join later, when that call ends and the lobby is built
    val effectiveAutoJoinRoomId = conferenceEffectiveAutoJoin(callRunning, autoJoinRoomId)

    suspend fun showLobby() {
        statusLine.show()
        val availability =
            guarded { rpcService<IConferenceService>().getAvailability() }
                ?: run {
                    statusLine.content = tr("Videokonferenzen konnten nicht geladen werden.")
                    return
                }
        statusLine.hide()
        // V1.9.124: the organisation's noise suppression default, known before the first join click (see NoiseSuppressionWarmup)
        NoiseSuppressionWarmup.remember(availability.noiseSuppressionDefault)
        if (!availability.enabled) {
            renderDisabledPanel(lobbyPanel)
            return
        }
        // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt" -- a federated guest gets an
        // entirely different lobby: no "Besprechung jetzt starten" (createRoom is ACTIVE-only) and
        // no "Aktive Besprechungen" list (listActiveRooms is ACTIVE-only and would 403 on every
        // load, exactly the confusing generic toast this wave exists to avoid -- see design review
        // "Accepted as planned"). See [renderGuestLobby]. V1.9.126: the decision is the session's STATUS
        // (GUEST or FRIEND = non-member, see [conferenceLobbyKindOf]), never `isGuest` -- a FRIEND is not
        // a federated guest (`isGuest == false`) but has exactly the same conference rights.
        if (conferenceLobbyKindOf(AppState.session) == ConferenceLobbyKind.GUEST_LOBBY) {
            // V1.5.1 Mobile App: no federation-guest-consent UI on mobile yet (see
            // Lapis-Cloud-Mobile's docs/known-limitations.adoc) -- autoJoinRoomId is simply
            // ignored for a GUEST/FRIEND caller, same as it always was for the web guest lobby.
            renderGuestLobby(lobbyPanel, callPanel, setActiveSession, rejoinGuard, lobbyReturn)
        } else {
            // The title-row slot is only read in THIS branch (lazy getter): guest lobby, lock panel and load error get no empty slot.
            renderLobby(lobbyPanel, callPanel, setActiveSession, rejoinGuard, header.actionSlot, effectiveAutoJoinRoomId, lobbyReturn)
        }
    }

    // After the call ended while this screen is shown: show the lobby again (the first time it is built, later only refreshed).
    ConferenceLobbyPort.set(screenToken) {
        if (lobbyReturn.rendered) {
            setConferenceLobbyVisible(lobbyPanel, true)
            lobbyReturn.refresh()
        } else {
            AppScope.launch { showLobby() }
        }
    }
    ConferenceDock.attachView(screenToken, fromBar)

    if (callRunning) {
        // A call is running (or just stopped): this screen shows its view, never a second lobby and never a second join.
        statusLine.hide()
        if (autoJoinRoomId != null && autoJoinRoomId != ConferenceDock.roomId) {
            root.div(tr("Sie sind bereits in einer Besprechung. Verlassen Sie diese zuerst.")) {
                addCssClasses("alert alert-warning")
                setAttribute("role", "status")
            }
        }
        return
    }
    if (autoJoinEventId != null) {
        // V1.9.113: this route exists to enter ONE event's conference -- never a lobby first. Anything but a successful entry falls back to
        // the normal lobby (the message of the outcome was shown), so the person is never left on an empty screen.
        statusLine.hide()
        val eventNotice = root.vPanel(spacing = 8)
        AppScope.launch {
            val entered =
                joinEventAndEnterCall(
                    eventId = autoJoinEventId,
                    noticeHost = eventNotice,
                    lobbyPanel = lobbyPanel,
                    callPanel = callPanel,
                    setActiveSession = setActiveSession,
                    rejoinGuard = rejoinGuard,
                    onReturnedToLobby = { ConferenceLobbyPort.current?.invoke() },
                )
            eventNotice.removeAll()
            if (!entered) showLobby()
        }
        return
    }
    AppScope.launch { showLobby() }
}

/** Which lobby a session gets in the conference screen (V1.9.126). */
internal enum class ConferenceLobbyKind { GUEST_LOBBY, MEMBER_LOBBY }

/**
 * True for a session whose status is in [MemberStatusSets.NON_MEMBER] (GUEST, FRIEND, and since V1.9.298 DONOR): decides the LOBBY (no "start",
 * no list of running rooms) and whether `getRoom` may be asked. `null` (no session) is not a non-member. Whether somebody is a GUEST of the
 * room (consent dialog, short token) is [isConferenceGuest].
 */
internal fun isConferenceNonMember(session: SessionInfoDto?): Boolean = session != null && session.status in MemberStatusSets.NON_MEMBER

/** V1.9.298 -- True only for [MemberStatusSets.CONFERENCE_GUEST] (GUEST/FRIEND): these see the consent dialog. A donor joins like a member. */
internal fun isConferenceGuest(session: SessionInfoDto?): Boolean = session != null && session.status in MemberStatusSets.CONFERENCE_GUEST

/** True for every status that must acknowledge the consent text before joining ([MemberStatusSets.CONSENT_REQUIRED]: GUEST, FRIEND, DONOR). */
internal fun isConferenceConsentRequired(session: SessionInfoDto?): Boolean =
    session != null && session.status in MemberStatusSets.CONSENT_REQUIRED

/** V1.9.298 -- a donor: signs in, enters a room by its id from an invitation, but is neither a guest nor a member of the room. */
internal fun isConferenceDonor(session: SessionInfoDto?): Boolean = session?.status == MemberStatus.DONOR

/** Pure lobby decision: every non-member (GUEST and FRIEND) gets the guest lobby, everyone else the member lobby. */
internal fun conferenceLobbyKindOf(session: SessionInfoDto?): ConferenceLobbyKind =
    if (isConferenceNonMember(session)) ConferenceLobbyKind.GUEST_LOBBY else ConferenceLobbyKind.MEMBER_LOBBY

/** Intro sentence of the guest lobby; a FRIEND has no home server (V1.9.126). */
internal fun conferenceGuestLobbyIntro(session: SessionInfoDto?): String =
    if (session?.status == MemberStatus.DONOR) {
        tr("Geben Sie die Raum-Kennung aus Ihrer Einladung ein, um der Besprechung beizutreten.")
    } else if (session?.status == MemberStatus.FRIEND) {
        tr(
            "Sie sind mit Ihrem Freund-Konto auf diesem Server angemeldet. Geben Sie die Raum-Kennung aus Ihrer " +
                "Einladung ein, um der Besprechung beizutreten.",
        )
    } else {
        tr(
            "Sie sind über Ihren eigenen Heimserver angemeldet. Geben Sie die Raum-Kennung aus Ihrer " +
                "Einladung ein, um einer Besprechung auf diesem Server beizutreten.",
        )
    }

/** Responsibility line of the guest consent dialog; the "not your home server" clause only fits a federated guest. */
internal fun conferenceGuestConsentControllerLine(info: ConferenceGuestJoinInfoDto): String =
    if (info.callerIsGuest) {
        tr(
            "Diese Organisation ist für die Verarbeitung Ihrer Audio-, Video- und Chatdaten in dieser " +
                "Besprechung verantwortlich -- nicht Ihr eigener Heimserver.",
        )
    } else {
        tr("Diese Organisation ist für die Verarbeitung Ihrer Audio-, Video- und Chatdaten in dieser Besprechung verantwortlich.")
    }

/** Help text for moderators under the guest-access row (V1.9.126). */
internal fun conferenceGuestAccessHelpText(): String =
    tr(
        "Als Gäste gelten Personen ohne Mitgliedschaft: Freund-Konten auf diesem Server und Konten anderer Server. " +
            "Schicken Sie ihnen nach dem Freischalten die Einladung.",
    )

/** A deep link that met a running call is consumed by that call's screen: the lobby built later (call ended) must not auto-join. */
internal fun conferenceEffectiveAutoJoin(
    callRunning: Boolean,
    autoJoinRoomId: String?,
): String? = if (callRunning) null else autoJoinRoomId

/** What a screen's lobby offers the call when it ends while the screen is shown: set by the lobby that was built, read by the screen. */
private class ConferenceLobbyReturn {
    var rendered = false
    var refresh: () -> Unit = {}
}

/**
 * The root panel of [renderConferenceScreen], with [onTeardown] registered as its destroy hook BEFORE the panel
 * is added to [this] container.
 *
 * Order is load-bearing (see [addWithLifecycle]): the panel is added to an already mounted container, so it
 * renders immediately; a hook registered on it afterwards changes its snabbdom key, the next patch of the
 * page (the availability RPC finishing and hiding `statusLine`, a toast, ...) replaces the element and runs
 * the destroy hook on the LIVE screen. That used to remove the `beforeunload` listener that disconnects a
 * running LiveKit session on tab close, right after the screen came up. Guarded by
 * `ConferenceScreenRootLifecycleDomTest`.
 */
internal fun Container.conferenceScreenRoot(onTeardown: () -> Unit): VPanel =
    addWithLifecycle(
        VPanel(spacing = 14) {
            // V1.2.10 -- Root-Ursache des mobilen 960px-Overflows (Plan Abschnitt 0): eine feste
            // Pixelbreite ohne Fallback lässt `scrollWidth` auf schmalen Viewports nie unter 960px fallen,
            // egal wie sehr die Call-Ansicht selbst mobil optimiert wird. Fix nach dem bereits im Repo
            // etablierten Muster (PasswordResetDeepLinkScreen.kt/VerifyEmailDeepLinkScreen.kt): `maxWidth`
            // statt `width` für die feste Obergrenze, `width = 100.perc` für den Schrumpf auf schmale
            // Viewports. Dieselbe hartcodierte-Breite-ohne-Fallback-Falle besteht auf elf weiteren Screens
            // (Dashboard etc.) -- bewusst NICHT Teil dieser Welle, siehe CHANGELOG.md.
            // V1.9.104: the 960 px column and its centring live in the class `lapis-conference-root` (theme.css), NOT inline: an inline
            // `max-width` beats every class. While the call is visible, `html.lapis-conference-call-visible` (set by
            // `ConferenceDock.applyHostVisibility`) lifts the cap.
            addCssClass("lapis-conference-root")
            width = 100.perc
        },
        onDestroy = onTeardown,
    )

/**
 * The inline-rename input of the conference title row: autofocus plus Enter-to-submit, both wired through a
 * raw-DOM insert hook (same discipline the chat composer used before V1.9.66 for its Enter-to-send hook).
 *
 * Built by constructor and added with [addWithLifecycle] so the hook exists BEFORE the input is rendered. The
 * previous version added the input first and registered the hook afterwards -- as the last statement of the
 * edit mode, with nothing patching the tree after it. The hook then did not fire until some unrelated widget
 * of the call screen happened to patch (seconds later, or on the next chat message): no autofocus, Enter did
 * nothing, and once it finally fired the focus jumped into the input. Guarded by `LateHookAuditDomTest`.
 */
internal fun Container.titleEditInput(
    initialTitle: String,
    onSubmit: () -> Unit,
): Text =
    addWithLifecycle(
        Text(value = initialTitle) { addCssClasses("flex-grow-1") },
        onInsert = { vnode ->
            val root = vnode.elm as? HTMLElement
            val inputElement = (root as? HTMLInputElement) ?: root?.querySelector("input") as? HTMLInputElement
            inputElement?.focus()
            inputElement?.addEventListener("keydown", { event ->
                val keyEvent = event as? KeyboardEvent
                if (keyEvent?.key == "Enter") {
                    keyEvent.preventDefault()
                    onSubmit()
                }
            })
        },
    )

/**
 * Jobs' design-review verdict, D-item "Handle the getAvailability enabled=false case": an explicit
 * German notice panel, not a failing call and not a bare muted text line -- see file KDoc "The
 * `getAvailability` gate". Text matches the wave plan's own literal copy.
 */
private fun renderDisabledPanel(panel: SimplePanel) {
    panel.removeAll()
    panel.show()
    val alert = panel.div { addCssClasses("alert alert-secondary") }
    alert.div(tr("Videokonferenz ist auf diesem Server nicht konfiguriert.")) { addCssClass("fw-bold") }
    alert.div(tr("Bitte wenden Sie sich an Ihre Administration, falls Sie diese Funktion benötigen.")) {
        addCssClasses("small text-muted mb-0")
    }
}

// ================================================================================================
// Lobby: create-room form + active-room list
// ================================================================================================

private fun renderLobby(
    lobbyPanel: SimplePanel,
    callPanel: SimplePanel,
    setActiveSession: (LiveKitRoomSession?) -> Unit,
    rejoinGuard: AutoRejoinGuard,
    headerAction: Container,
    autoJoinRoomId: String? = null,
    lobbyReturn: ConferenceLobbyReturn = ConferenceLobbyReturn(),
) {
    lobbyPanel.removeAll()

    // V1.5.1 Mobile App -- guards against re-triggering the auto-join on a LATER loadRooms()
    // call (e.g. the user hits "Aktualisieren", or a room card's own join flow calls
    // refreshLobby()): the deep link should only ever drive ONE automatic join attempt per
    // screen visit, exactly like a human only clicks "Beitreten" once.
    var autoJoinConsumed = false

    // Wave 4 "Politur", D1: single-button "start now" flow -- no title-entry form for the common,
    // spontaneous case. See file KDoc "Wave 4 -- D1".
    // V1.9.51 (R36B): the start action sits in the title row, like every other "new" action. The lobby is rebuilt on every call of
    // this function, so the slot is emptied first (no duplicates).
    headerAction.removeAll()
    val startButton = newActionButton(ActionIcon.ADD, tr("Besprechung jetzt starten"), ButtonStyle.OUTLINEPRIMARY)
    headerAction.add(startButton)
    registerConferenceLobbyHeaderAction(lobbyPanel, headerAction)
    setConferenceLobbyVisible(lobbyPanel, true)

    lobbyPanel.h2(tr("Aktive Besprechungen")) { addCssClass("h5") }
    val refreshRow = lobbyPanel.hPanel(spacing = 8) { addCssClasses("align-items-center") }
    val refreshButton = refreshRow.actionButton(ActionIcon.REFRESH, tr("Aktualisieren"), style = ButtonStyle.OUTLINESECONDARY)
    val roomsPanel = lobbyPanel.vPanel(spacing = 8)

    // Wave 2 "Aufzeichnung", D9: recordings OUTLIVE their room, so this section belongs in the
    // LOBBY, not only inside a live call -- see ConferenceRecordingsPanel.kt's own file KDoc.
    val recordingsSection = lobbyPanel.vPanel(spacing = 8)

    // V1.9.295: a second refresh while the first is still on its way must not paint twice (two requests per refresh now)
    var loadGeneration = 0

    fun loadRooms() {
        val generation = ++loadGeneration
        roomsPanel.removeAll()
        roomsPanel.div(tr("Wird geladen …")) { addCssClasses("text-muted small") }
        AppScope.launch {
            val rooms = guarded { rpcService<IConferenceService>().listActiveRooms() } ?: return@launch
            val events = loadRunningEventConferences()
            if (generation != loadGeneration) return@launch
            roomsPanel.removeAll()
            if (rooms.isEmpty() && events.isEmpty()) {
                roomsPanel.div(tr("Derzeit keine aktive Besprechung.")) { addCssClasses("text-muted small") }
            } else {
                events.forEach { entry -> renderEventConferenceRow(roomsPanel, entry) }
                rooms.forEach { room ->
                    renderRoomCard(roomsPanel, room, lobbyPanel, callPanel, setActiveSession, rejoinGuard) {
                        loadRooms()
                        renderConferenceRecordingsPanel(recordingsSection)
                    }
                }
            }
            // V1.5.1 Mobile App -- see renderConferenceScreen's autoJoinRoomId KDoc. If the room
            // is not (or no longer) in this list, nothing happens here: the screen simply shows
            // the normal room list rendered above, no error dialog.
            if (!autoJoinConsumed && autoJoinRoomId != null) {
                val targetRoom = rooms.find { it.id == autoJoinRoomId }
                if (targetRoom != null) {
                    autoJoinConsumed = true
                    joinConferenceRoomAndEnterCall(targetRoom, lobbyPanel, callPanel, setActiveSession, rejoinGuard) {
                        loadRooms()
                        renderConferenceRecordingsPanel(recordingsSection)
                    }
                }
            }
        }
    }

    // Reused by BOTH the room-card join flow (unchanged behaviour) and the new single button below
    // -- one place, not duplicated at each call site.
    val refreshLobby: () -> Unit = {
        loadRooms()
        renderConferenceRecordingsPanel(recordingsSection)
    }

    lobbyReturn.refresh = refreshLobby
    lobbyReturn.rendered = true

    refreshButton.onClick { refreshLobby() }
    renderConferenceRecordingsPanel(recordingsSection)

    // D1: create -> join -> enterCall in one click. Uses the exact SAME two, already-authorization-
    // gated RPC calls the old form-based flow used (createRoom/joinRoom, both server-side
    // requireActiveMembership-gated, see IConferenceService KDoc) -- no new, weaker RPC surface.
    // runGuardedAction: a second click while the first still runs is a no-op (exactly one room); `disabled` is restored in its finally.
    startButton.onClick {
        ConferenceJoinLeaveSounds.unlockFromGesture()
        NoiseSuppressionWarmup.unlockFromGesture()
        runGuardedAction(startButton) {
            // V1.9.70: one conference per tab -- no room is created while another call (or its end state) is still in the dock
            if (!ConferenceDock.canJoin()) return@runGuardedAction
            startButton.text = tr("Wird gestartet …")
            val now = organizationNow()
            val room =
                guarded {
                    rpcService<IConferenceService>().createRoom(ConferenceRoomInput(title = conferenceDefaultRoomTitle(now)))
                }
            if (room == null) {
                startButton.text = tr("Besprechung jetzt starten")
                return@runGuardedAction
            }
            // The room now exists and is visible in "Aktive Besprechungen" regardless of what
            // joinRoom does next -- Norman: visible system status, recoverable if the next step
            // fails (see file KDoc "Wave 4 -- D1").
            refreshLobby()
            // a deliberate join starts a fresh window (the dock resets the guard) and takes the single seat of the tab
            if (!ConferenceDock.beginJoin(room.id)) {
                startButton.text = tr("Besprechung jetzt starten")
                return@runGuardedAction
            }
            val generation = ConferenceDock.generation
            val token = guarded { rpcService<IConferenceService>().joinRoom(room.id) }
            if (token != null) {
                // the call was ended hard (sign-out, language change) while the token was on its way: no device may be switched on
                if (!ConferenceDock.isCurrent(generation)) {
                    startButton.text = tr("Besprechung jetzt starten")
                    return@runGuardedAction
                }
                enterCall(ConferenceCallTarget.MainRoom(room), token, lobbyPanel, callPanel, setActiveSession, rejoinGuard, refreshLobby)
                // V1.9.218: reset only AFTER the lobby is hidden; before, the start button flashed up again with its resting text while the call opened.
                // Still needed: the button is shown again when the person returns to the lobby.
                startButton.text = tr("Besprechung jetzt starten")
            } else {
                startButton.text = tr("Besprechung jetzt starten")
                ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
            }
            // else: guarded {} already toasted the error; the room stays in the already-refreshed
            // list for a manual "Beitreten" retry -- never silently lost.
        }
    }

    loadRooms()
}

private fun renderRoomCard(
    panel: SimplePanel,
    room: ConferenceRoomDto,
    lobbyPanel: SimplePanel,
    callPanel: SimplePanel,
    setActiveSession: (LiveKitRoomSession?) -> Unit,
    rejoinGuard: AutoRejoinGuard,
    onReturnedToLobby: () -> Unit,
) {
    val card = panel.hPanel(spacing = 8) { addCssClasses("border rounded p-2 align-items-center flex-wrap") }
    val infoCell = card.vPanel(spacing = 2) { addCssClasses("flex-grow-1") }
    // Security audit W6b follow-up round 3 (major finding A): a room title is member-editable free text
    // rendered as raw widget content -- sanitize before KVision can resolve a forged marker on render.
    infoCell.div(sanitizeUntrustedI18nText(room.title)) { addCssClasses("fw-bold") }
    infoCell.div(gettext("Erstellt von %1 · %2 Teilnehmende", room.createdByDisplayName, room.liveParticipantCount)) {
        addCssClasses("text-muted small")
    }
    if (room.myRole == ConferenceRole.MODERATOR) {
        infoCell.statusBadge(tr("Sie sind Moderator"), "primary")
    }
    // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt", design review D5 -- an ACTIVE member
    // deciding whether to join deserves to know outsiders may be present BEFORE joining, not only
    // after. Same "Gastzugang"/"info" vocabulary the in-call status badge (D3) uses.
    if (room.allowFederationGuests) {
        infoCell.statusBadge(tr("Gastzugang offen"), "info")
    }
    val joinButton = card.button(tr("Beitreten"), style = ButtonStyle.PRIMARY)
    joinButton.onClick {
        // V1.9.120: the tones need an audio context that was created inside a click, before the first await
        ConferenceJoinLeaveSounds.unlockFromGesture()
        NoiseSuppressionWarmup.unlockFromGesture()
        joinButton.disabled = true
        AppScope.launch {
            joinConferenceRoomAndEnterCall(room, lobbyPanel, callPanel, setActiveSession, rejoinGuard, onReturnedToLobby)
            joinButton.disabled = false
        }
    }
}

private external fun encodeURIComponent(value: String): String

/** V1.9.295 -- an old server (no route) or any failure is an empty list: no toast, the room list still renders. */
internal suspend fun loadRunningEventConferences(): List<RunningEventConferenceDto> =
    try {
        rpcService<IConferenceService>().listRunningEventConferences()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyList()
    }

/**
 * V1.9.295 -- one running event conference in the lobby. Information and a link to the event page ONLY: no join button, no click handler
 * on the card; taking part stays `IEventService.joinEventOnline` on the event page. The server sends no room id.
 */
internal fun renderEventConferenceRow(
    panel: SimplePanel,
    entry: RunningEventConferenceDto,
) {
    val eventUuid = runCatching { Uuid.parse(entry.eventId) }.getOrNull() ?: return
    val title = sanitizeUntrustedI18nText(entry.eventTitle)
    val card = panel.hPanel(spacing = 8) { addCssClasses("border rounded p-2 align-items-center flex-wrap") }
    val infoCell = card.vPanel(spacing = 2) { addCssClasses("flex-grow-1") }
    infoCell.div(title) { addCssClasses("fw-bold") }
    infoCell.div {
        addCssClasses("text-muted small")
        weekdayDateTimeSpan(entry.startsAt)
        span(" – ")
        if (entry.startsAt.date == entry.endsAt.date) span(timeToken(entry.endsAt)) else weekdayDateTimeSpan(entry.endsAt)
    }
    val hint =
        when (entry.participation) {
            EventConferenceParticipation.OPEN_TO_YOU -> tr("Die Videokonferenz läuft. Sie nehmen über die Veranstaltungsseite teil.")
            EventConferenceParticipation.REGISTRATION_REQUIRED ->
                tr("Die Videokonferenz läuft. Teilnehmen kann nur, wer zur Veranstaltung angemeldet und bestätigt ist.")
            EventConferenceParticipation.NOT_YET_OPEN ->
                tr("Die Videokonferenz wird vorbereitet. Die Teilnahme öffnet auf der Veranstaltungsseite.")
        }
    infoCell.div(hint) { addCssClasses("text-muted small") }
    infoCell.statusBadge(tr("Veranstaltung"), "secondary")
    val link = card.actionLink(ActionIcon.NEXT, tr("Zur Veranstaltung"), "#/events/${encodeURIComponent(eventUuid.toString())}")
    link.addCssClasses("btn btn-outline-primary")
    link.setAttribute("aria-label", gettext("Zur Veranstaltung „%1“", title))
}

/**
 * V1.5.1 Mobile App -- factored out of [renderRoomCard]'s "Beitreten" click handler so
 * [renderLobby]'s `autoJoinRoomId` auto-join can call the EXACT same join-then-`enterCall` path,
 * not a second, parallel one. Uses the same [IConferenceService.joinRoom] RPC call every other
 * join already goes through -- no new authorization surface.
 */
private suspend fun joinConferenceRoomAndEnterCall(
    room: ConferenceRoomDto,
    lobbyPanel: SimplePanel,
    callPanel: SimplePanel,
    setActiveSession: (LiveKitRoomSession?) -> Unit,
    rejoinGuard: AutoRejoinGuard,
    onReturnedToLobby: () -> Unit,
) {
    // a deliberate join starts a fresh window (the dock resets the guard) and takes the single seat of the tab; a second click is a no-op
    if (!ConferenceDock.beginJoin(room.id)) return
    val generation = ConferenceDock.generation
    val token = guarded { rpcService<IConferenceService>().joinRoom(room.id) }
    if (token != null) {
        if (!ConferenceDock.isCurrent(generation)) return
        enterCall(ConferenceCallTarget.MainRoom(room), token, lobbyPanel, callPanel, setActiveSession, rejoinGuard, onReturnedToLobby)
    } else {
        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
    }
}

// ================================================================================================
// Event conference entry: V1.9.113 "Online-Teilnahme an Veranstaltungen"
// ================================================================================================

/**
 * The route `#/conference-event/:eventId`: asks the server to let the person into the online conference of an event
 * ([network.lapis.cloud.shared.rpc.IEventService.joinEventOnline] -- the ONLY way into an event room; `joinRoom` refuses it) and, on
 * [network.lapis.cloud.shared.domain.EventOnlineOutcome.JOINED], runs the SAME [enterCall] every other join uses.
 *
 * A GUEST/FRIEND account (not a member) first acknowledges the event notice ([EventGuestNotice]); a member needs nothing. A room that
 * is still being created ([network.lapis.cloud.shared.domain.EventOnlineOutcome.PREPARING]) is asked again up to three times, one second
 * apart. For an encounter-space event the answer is only the space id -- the person then continues in the encounter room (its own entry
 * rules apply). Returns `true` iff a call was entered (or the person was sent on); on `false` the outcome was already announced.
 */
private suspend fun joinEventAndEnterCall(
    eventId: String,
    noticeHost: SimplePanel,
    lobbyPanel: SimplePanel,
    callPanel: SimplePanel,
    setActiveSession: (LiveKitRoomSession?) -> Unit,
    rejoinGuard: AutoRejoinGuard,
    onReturnedToLobby: () -> Unit,
    // V1.9.156: `true` on the one repeat after the server said the capture text changed while the person was reading it.
    consentRetried: Boolean = false,
): Boolean {
    val nonMember = isConferenceGuest(AppState.session)
    // V1.9.156: a released event needs the capture consent of EVERY participant; the server decides (never the client) and sends the text to show.
    val captureState = guarded { rpcService<IEventService>().getEventCaptureState(eventId) } ?: return false
    val captureNotice = captureState.notice?.takeIf { captureState.noticeRequired }
    var captureConsent: EventCaptureAcknowledgmentInput? = null
    val consent: ConferenceGuestConsentAcknowledgmentInput?
    if (captureNotice != null) {
        // The same text acknowledged earlier in this tab (a reconnect) is not asked again; a new version always is.
        if (!EventCaptureConsentMemory.covers(eventId, captureNotice)) {
            if (!awaitEventCaptureNotice(noticeHost, captureNotice, withGuestNotice = nonMember)) return false
            EventCaptureConsentMemory.remember(eventId, captureNotice)
        }
        captureConsent = EventCaptureAcknowledgmentInput(consentVersion = captureNotice.versionLabel, consentSha256 = captureNotice.sha256)
        consent =
            if (nonMember) {
                ConferenceGuestConsentAcknowledgmentInput(
                    consentVersion = EventGuestNoticeCapture.VERSION,
                    consentSha256 = EventGuestNoticeCapture.SHA256,
                )
            } else {
                null
            }
    } else {
        consent =
            if (nonMember) {
                if (!awaitEventGuestNotice(noticeHost)) return false
                ConferenceGuestConsentAcknowledgmentInput(
                    consentVersion = EventGuestNotice.VERSION,
                    consentSha256 = EventGuestNotice.SHA256,
                )
            } else {
                null
            }
    }
    // one conference per tab; a second click is a no-op
    if (!ConferenceDock.beginJoin("event:$eventId")) return false
    val generation = ConferenceDock.generation
    var consentStale = false

    // The text can change between the look and the join (a new version was published): not an error, the dialog is shown again with the new text.
    suspend fun attemptJoin(): EventOnlineJoinResultDto? =
        guarded {
            try {
                rpcService<IEventService>().joinEventOnlineWithCapture(eventId, consent, captureConsent)
            } catch (e: EventCaptureNoticeOutdatedException) {
                consentStale = true
                null
            } catch (e: EventCaptureNoticeRequiredException) {
                consentStale = true
                null
            }
        }
    var result = attemptJoin()
    var attempts = 0
    while (result?.outcome == EventOnlineOutcome.PREPARING && attempts < EVENT_PREPARING_RETRIES) {
        attempts++
        delay(EVENT_PREPARING_RETRY_MS)
        if (!ConferenceDock.isCurrent(generation)) return false
        result = attemptJoin()
    }
    if (consentStale) {
        EventCaptureConsentMemory.forget(eventId)
        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
        if (consentRetried) {
            notifyError(tr("Der Hinweis hat sich geändert. Bitte versuchen Sie es erneut."))
            return false
        }
        return joinEventAndEnterCall(
            eventId = eventId,
            noticeHost = noticeHost,
            lobbyPanel = lobbyPanel,
            callPanel = callPanel,
            setActiveSession = setActiveSession,
            rejoinGuard = rejoinGuard,
            onReturnedToLobby = onReturnedToLobby,
            consentRetried = true,
        )
    }
    if (result == null || result.outcome != EventOnlineOutcome.JOINED) {
        result?.let { notifyError(eventOnlineOutcomeMessage(it.outcome, it.opensAt).orEmpty()) }
        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
        return false
    }
    val spaceId = result.encounterSpaceId
    if (spaceId != null) {
        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
        navigateTo("${Routes.ENCOUNTER}/$spaceId")
        return true
    }
    val token = result.token
    val room = token?.let { guarded { rpcService<IConferenceService>().getRoom(it.roomId) } }
    if (token == null || room == null) {
        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
        return false
    }
    // the call was ended hard (sign-out, language change) while the token was on its way: no device may be switched on
    if (!ConferenceDock.isCurrent(generation)) return false
    ConferenceDock.adoptRoomId(token.roomId)
    enterCall(
        target = ConferenceCallTarget.MainRoom(room),
        joinToken = token,
        lobbyPanel = lobbyPanel,
        callPanel = callPanel,
        setActiveSession = setActiveSession,
        rejoinGuard = rejoinGuard,
        onReturnedToLobby = onReturnedToLobby,
        initialCaptureLive = result.captureLive,
    )
    return true
}

private const val EVENT_PREPARING_RETRIES = 3
private const val EVENT_PREPARING_RETRY_MS = 1000L

/**
 * Shows the event notice ([EventGuestNotice.TEXT]) with a confirmation box and a "Beitreten" button in [host] and suspends until the person
 * confirms (`true`) or the host is torn down by a route change (never resumes then -- the coroutine ends with the screen). The button
 * stays disabled until the box is ticked.
 */
private suspend fun awaitEventGuestNotice(host: SimplePanel): Boolean {
    val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
    host.removeAll()
    // The form grammar: the box is REQUIRED, the button is busy-guarded, an unticked box shows its error at the box.
    val form = host.lapisForm()
    form.panel.div(tr("Ihr Name ist für alle Teilnehmenden sichtbar. Ihr Mikrofon ist zu Beginn aus. Es wird nichts aufgezeichnet.")) {
        addCssClasses("alert alert-info mb-0")
        setAttribute("role", "note")
    }
    form.checkField(
        label = tr("Ich habe den Hinweis gelesen."),
        required = true,
        requiredMessage = tr("Bitte bestätigen Sie den Hinweis."),
    )
    val joinButton = Button(tr("Beitreten"), style = ButtonStyle.PRIMARY)
    form.buttons(primary = joinButton)
    joinButton.onClick {
        ConferenceJoinLeaveSounds.unlockFromGesture()
        NoiseSuppressionWarmup.unlockFromGesture()
        form.submit(joinButton) { decision.complete(true) }
    }
    return decision.await()
}

// ================================================================================================
// Guest lobby: V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt"
// ================================================================================================

/**
 * A federated guest's own lobby -- deliberately NOT [renderLobby] with a few items hidden: no
 * "Besprechung jetzt starten" button ([IConferenceService.createRoom] is ACTIVE-only) and no
 * "Aktive Besprechungen" list ([IConferenceService.listActiveRooms] is ACTIVE-only and would 403
 * on every load, producing exactly the confusing generic "Keine Berechtigung" toast this whole
 * wave exists to avoid -- see [AppState.guarded] KDoc). A guest instead pastes a room id from an
 * out-of-band invitation (see [conferenceInviteText]) into a plain text field.
 *
 * No `#/conference/:roomId` deep link -- deliberately deferred, see [IConferenceService] KDoc
 * "Federated guest join": this codebase has zero parameterized Navigo routes today, and
 * introducing one was judged the wrong risk to add inside a trust-boundary wave.
 */
private fun renderGuestLobby(
    lobbyPanel: SimplePanel,
    callPanel: SimplePanel,
    setActiveSession: (LiveKitRoomSession?) -> Unit,
    rejoinGuard: AutoRejoinGuard,
    lobbyReturn: ConferenceLobbyReturn = ConferenceLobbyReturn(),
) {
    lobbyPanel.removeAll()
    setConferenceLobbyVisible(lobbyPanel, true)
    lobbyReturn.refresh = { renderGuestLobby(lobbyPanel, callPanel, setActiveSession, rejoinGuard, lobbyReturn) }
    lobbyReturn.rendered = true

    val donor = isConferenceDonor(AppState.session)
    lobbyPanel.h2(if (donor) tr("Besprechung beitreten") else tr("Als Gast beitreten")) { addCssClass("h5") }
    lobbyPanel.div(conferenceGuestLobbyIntro(AppState.session)) { addCssClasses("text-muted small") }

    val roomIdInput = lobbyPanel.text(label = tr("Raum-Kennung aus Ihrer Einladung"))
    val errorBox =
        lobbyPanel.div().apply {
            addCssClass("text-danger")
            hide()
        }
    val blockedBox =
        lobbyPanel.div {
            addCssClasses("alert alert-warning")
            hide()
        }
    val continueButton = lobbyPanel.actionButton(ActionIcon.NEXT, tr("Weiter"), style = ButtonStyle.PRIMARY)

    continueButton.onClick {
        errorBox.hide()
        blockedBox.hide()
        val raw = roomIdInput.value.orEmpty().trim()
        if (!Validation.looksLikeRoomId(raw)) {
            errorBox.content = tr("Diese Raum-Kennung ist ungültig. Bitte kopieren Sie sie vollständig aus Ihrer Einladung.")
            errorBox.show()
            return@onClick
        }
        continueButton.disabled = true
        AppScope.launch {
            val info = guarded { rpcService<IConferenceService>().getGuestJoinInfo(raw) }
            continueButton.disabled = false
            if (info == null) return@launch // guarded {} already toasted (unknown id, rate limit, ...)

            val reason = conferenceGuestJoinBlockedReason(info, callerIsDonor = donor)
            if (reason != null) {
                blockedBox.content = reason
                blockedBox.show()
                // The entered id stays in the field, button stays live -- a retry (e.g. after the
                // moderator flips the toggle) is one click, not a re-paste.
                return@launch
            }

            val proceed: (ConferenceGuestConsentAcknowledgmentInput?) -> Unit = { consent ->
                AppScope.launch {
                    // a deliberate join starts a fresh window (the dock resets the guard) and takes the single seat of the tab
                    if (!ConferenceDock.beginJoin(info.roomId)) return@launch
                    val generation = ConferenceDock.generation
                    val token = guarded { rpcService<IConferenceService>().joinRoom(info.roomId, consent) }
                    if (token == null) {
                        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
                    } else if (ConferenceDock.isCurrent(generation)) {
                        // Design review D14: a guest cannot call getRoom (ACTIVE-only), so a minimal
                        // local ConferenceRoomDto is synthesized from the two calls just made. It
                        // carries the REAL createdByMemberId/createdByDisplayName from
                        // getGuestJoinInfo -- the guest can see WHO the moderator is (D14), even
                        // though `canModerate` still structurally evaluates false for them
                        // (conferenceIsModerator compares the caller's OWN id, which a GUEST or FRIEND can
                        // never equal, since createRoom is ACTIVE-only -- see that function's KDoc).
                        val syntheticRoom =
                            ConferenceRoomDto(
                                id = info.roomId,
                                title = info.title,
                                description = "",
                                livekitRoomName = token.livekitRoomName,
                                createdByMemberId = info.createdByMemberId,
                                createdByDisplayName = info.createdByDisplayName,
                                createdAt = token.expiresAt,
                                endedAt = null,
                                active = true,
                                maxParticipants = 0,
                                liveParticipantCount = 0,
                                myRole = token.role,
                                allowFederationGuests = info.allowsFederationGuests,
                            )
                        enterCall(
                            ConferenceCallTarget.MainRoom(syntheticRoom),
                            token,
                            lobbyPanel,
                            callPanel,
                            setActiveSession,
                            rejoinGuard,
                            onReturnedToLobby = { renderGuestLobby(lobbyPanel, callPanel, setActiveSession, rejoinGuard, lobbyReturn) },
                        )
                    }
                }
            }
            // A donor is no guest of the room (member token, no cap) but a non-member: the server requires the same explicit consent (DSGVO proof).
            conferenceGuestConsentModal(info) { consent -> proceed(consent) }
        }
    }
}

/**
 * Pure, jsTest-covered: the honest, specific German reason a guest cannot join, or `null` if they
 * can. The reason comes from DTO DATA ([info]'s own fields), never from a server exception message
 * -- kilua-rpc never transmits those, see [AppState.guarded] KDoc. See
 * [ConferenceGuestJoinInfoDto] KDoc for the full rationale.
 */
internal fun conferenceGuestJoinBlockedReason(
    info: ConferenceGuestJoinInfoDto,
    // V1.9.298: a donor needs no `allowFederationGuests` release of the room (the server treats it like a member); only an ended room blocks it.
    callerIsDonor: Boolean = false,
): String? =
    when {
        // Security audit follow-up (untrusted-text sanitization gaps): info.title is member-editable free text.
        // The caller assigns the result straight to `blockedBox.content` (a bare local `val`, invisible to the
        // widget-text tripwire's assignment regex) -- sanitize here, at the single source of this return value,
        // so every caller stays safe regardless of how it is later rendered.
        !info.roomActive -> sanitizeUntrustedI18nText(gettext("Die Besprechung „%1\" ist bereits beendet.", info.title))
        callerIsDonor -> null
        !info.allowsFederationGuests && info.callerIsGuest ->
            sanitizeUntrustedI18nText(
                gettext(
                    "Die Besprechung „%1\" lässt derzeit keine Gäste anderer Server zu. " +
                        "Bitten Sie die Moderation, den Gastzugang für diesen Raum freizuschalten.",
                    info.title,
                ),
            )
        !info.allowsFederationGuests ->
            sanitizeUntrustedI18nText(
                gettext(
                    "Die Besprechung „%1\" lässt derzeit keine Gäste zu. " +
                        "Bitten Sie die Moderation, den Gastzugang für diesen Raum freizuschalten.",
                    info.title,
                ),
            )
        else -> null
    }

/**
 * Wave 5's most security-sensitive new interaction. [ConferenceGuestJoinInfoDto.disclaimer]'s
 * version/sha256 are held as read-only local values captured from the JUST-fetched DTO -- never
 * hardcoded, never rendered as editable fields, never re-derived client-side -- and resent
 * verbatim to `joinRoom` (via [conferenceGuestConsentInputOf]) so the server can constant-time-
 * verify the guest saw the CURRENT text. A stale client that displays an old text therefore cannot
 * silently bypass a text update: it resends the OLD version/hash it actually displayed, and the
 * server rejects it.
 *
 * Design review D7/D9: two layers -- layer 1 ([ConferenceGuestConsentDisclaimerDto.headline]/
 * `.keyPoints`, exactly two entries) rendered above the fold, unscrollable-past; layer 2 (the full
 * `.text`) in a scroll box beneath it, always present, never hidden behind a "Details anzeigen"
 * link. The org line ("Gastgeberin dieser Besprechung: {organizationName}") sits directly above
 * layer 1 -- self-evidently in view, no sentence needed explaining where to look for it (D8).
 * `role="note"` on the layer-1 block, `tabindex="0"` on the scroll box -- design review D17.
 */
private fun conferenceGuestConsentModal(
    info: ConferenceGuestJoinInfoDto,
    onConfirm: (ConferenceGuestConsentAcknowledgmentInput) -> Unit,
) {
    val d = info.disclaimer
    val modal = Modal(caption = tr("Als Gast beitreten"))
    // Security audit follow-up (untrusted-text sanitization gaps): info.title is the same member-editable free
    // text sanitized via room.title elsewhere in this file (renderRoomRow etc.).
    modal.div(sanitizeUntrustedI18nText(gettext("Besprechung: %1", info.title))) { addCssClasses("fw-bold") }
    // Security audit follow-up (untrusted-text sanitization gaps): organizationName is an admin-configured
    // instance display name, same untrusted-free-text category as info.title above -- sanitize the whole
    // composed result.
    modal.div(sanitizeUntrustedI18nText(gettext("Gastgeberin dieser Besprechung: %1", info.organizationName))) {
        addCssClasses("fw-bold mb-1")
    }
    modal.div(conferenceGuestConsentControllerLine(info)) { addCssClasses("text-muted small mb-2") }

    val layerOne = modal.div { setAttribute("role", "note") }
    layerOne.untrustedDiv(d.headline, className = "fw-bold mb-2")
    // Same untrusted DTO `d` as `d.headline` above -- goes through the untrustedDiv helper too, not a bare `div(point)`.
    d.keyPoints.forEach { point -> layerOne.untrustedDiv(point, className = "mb-2") }

    val scrollBox =
        modal.div {
            addCssClasses("border rounded p-2 mb-2")
        }
    untrustedContent(scrollBox, d.text)

    modal.div(gettext("Hinweistext-Version %1", d.version)) { addCssClasses("text-muted small mb-2") }

    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Hinweis gelesen -- als Gast beitreten"), style = ButtonStyle.PRIMARY).apply {
            onClick {
                modal.hide()
                onConfirm(conferenceGuestConsentInputOf(d))
            }
        },
    )
    modal.show()
}

/**
 * Extracted so a jsTest can PROVE the input sent to `joinRoom` is derived from the fetched DTO and
 * never hardcoded -- see [conferenceGuestConsentModal] KDoc.
 */
internal fun conferenceGuestConsentInputOf(d: ConferenceGuestConsentDisclaimerDto): ConferenceGuestConsentAcknowledgmentInput =
    ConferenceGuestConsentAcknowledgmentInput(consentVersion = d.version, consentSha256 = d.sha256)

/**
 * D6 fallback: clipboard `writeText` rejected, was blocked, or the API is absent entirely -- never
 * a silent no-op. A small modal with a read-only, pre-selected text area the moderator can still
 * copy by hand (Ctrl/Cmd+C).
 */
private fun showInviteTextFallback(
    parent: SimplePanel,
    inviteText: String,
) {
    val modal = Modal(caption = tr("Einladung kopieren"))
    modal.div(tr("Automatisches Kopieren war nicht möglich. Markieren Sie den Text unten und kopieren Sie ihn manuell.")) {
        addCssClasses("text-muted small mb-2")
    }
    val field = modal.textArea(value = inviteText, rows = 5) { addCssClasses("font-monospace") }
    field.readonly = true
    modal.addButton(newActionButton(ActionIcon.CLOSE, tr("Schließen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.show()
    // Audit fix: `select()` belongs to the <textarea> itself; `field.getElement()` is the form-group wrapper <div>, which has no `select` (TypeError).
    (field.input as? Widget)?.getElement()?.let { el -> el.asDynamic().select() }
}

/**
 * Design review D6, decided copy. `origin` is `window.location.origin`, never hardcoded -- see the
 * moderator "Einladung kopieren" call site.
 *
 * Security-audit fix: [organizationName] is nullable -- the caller has no organization name in
 * scope at the moderator "Einladung kopieren" call site by default (unlike the guest pre-join
 * lobby, which already has it from [network.lapis.cloud.shared.domain.ConferenceGuestJoinInfoDto]).
 * Substituting [roomTitle] for a missing organization name (the original bug: "Sie sind zur
 * Besprechung „X" bei X eingeladen.") is worse than omitting the clause entirely, so a `null`/blank
 * [organizationName] simply drops "bei {org}" rather than fabricating a wrong one.
 */
internal fun conferenceInviteText(
    origin: String,
    roomId: String,
    roomTitle: String,
    organizationName: String?,
): String {
    val hostedByClause = if (organizationName.isNullOrBlank()) "" else gettext(" bei %1", organizationName)
    return gettext(
        "Sie sind zur Besprechung „%1\"%2 eingeladen.\n" +
            "1. Melden Sie sich an: mit Ihrem Konto auf diesem Server oder über Ihren eigenen Heimserver.\n" +
            "2. Öffnen Sie %3/app#/conference\n" +
            "3. Geben Sie dort diese Raum-Kennung ein: %4",
        roomTitle,
        hostedByClause,
        origin,
        roomId,
    )
}

// ================================================================================================
// In-call view: video grid + control bar + chat + roster + moderator actions
// ================================================================================================

/** One video tile's raw-DOM structure -- see [enterCall] "Raw DOM for the tile grid" for why this
 * is plain `HTMLElement` manipulation rather than KVision widgets. */
private class ConferenceTileEntry(
    val identity: String,
    var displayName: String,
    val isLocal: Boolean,
    val element: HTMLElement,
    val mediaSlot: HTMLElement,
    val nameBadge: HTMLElement,
    val micBadge: HTMLElement,
    /**
     * V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt", design review D12 -- a DEDICATED,
     * separately-positioned marker (top-left corner, `micBadge` owns top-right, `nameBadge` owns
     * bottom-left), never a suffix appended to `nameBadge`'s own text. `nameBadge` truncates with
     * ellipsis at 85% tile width, so a `" · Gast"` suffix would be the FIRST thing eaten for any
     * long display name -- exactly the federated guests whose `display_name` comes from a foreign
     * server's unclamped `name` claim. Hidden by default, shown/populated by `setTileGuest`.
     */
    val guestBadgeEl: HTMLElement,
    /**
     * V1.9.85 -- the active-speaker plaque (symbol + the word "spricht"), built ONCE in `buildTile`, hidden by default, only toggled
     * by `setTileSpeaking`; `aria-hidden`, no role, no live region (see `conference-dock.adoc`, "Active-speaker mark").
     */
    val speakingBadge: HTMLElement,
    /**
     * V1.9.127 -- the layer that carries this tile's reactions (transient children, at most three) and the raised-hand badge ("Hand gehoben"),
     * both built ONCE in `buildTile` and only filled / toggled afterwards -- the tile element itself is never recreated.
     */
    val reactionLayer: HTMLElement,
    val handBadge: HTMLElement,
    var hasCamera: Boolean = false,
    var hasMic: Boolean = false,
    /** V1.9.108: LiveKit reports this person's published microphone as muted (the real `TrackMuted` signal; the local tile uses `hasMic` alone). */
    var micMuted: Boolean = false,
    /**
     * V1.9.108: a server packet said a moderator muted this microphone (only the person themselves and the moderators are told). Lifted by
     * the next unmute of this person; shown as "Von der Moderation stummgeschaltet".
     */
    var mutedByModeration: Boolean = false,
    /** V1.9.71: the one `<video>` of this tile (created by `setTileVideo`), for the floating window to lend; `null` without a camera picture. */
    var video: org.w3c.dom.HTMLVideoElement? = null,
    /** V1.9.85: whether the tile currently carries the active-speaker mark (the setter returns early on no change). */
    var speaking: Boolean = false,
    /** V1.9.85: the symbol in this identity's CURRENT roster row (the list is rebuilt by `refreshRoster`; this is re-set each time). */
    var rosterSpeakingMark: Widget? = null,
    /** V1.9.115: the pin toggle of this tile (`null` on the own tile and on a screen-share tile). */
    var pinButton: HTMLElement? = null,
)

private fun enterCall(
    target: ConferenceCallTarget,
    joinToken: ConferenceJoinTokenDto,
    lobbyPanel: SimplePanel,
    callPanel: SimplePanel,
    setActiveSession: (LiveKitRoomSession?) -> Unit,
    rejoinGuard: AutoRejoinGuard,
    onReturnedToLobby: () -> Unit,
    // V1.9.70: what microphone and camera start as. A deliberate join switches both on; every AUTOMATIC re-entry (breakout, recall,
    // resume) passes the last wish of the person -- with the view undocked a camera they had switched off must not come back on unseen.
    initialDevices: ConferenceDeviceIntent = conferenceInitialDevices(null),
    // V1.9.156: the state of the capture banner of an EVENT room at the moment of the join (null for every other call).
    initialCaptureLive: EventCaptureLiveDto? = null,
) {
    // V1.9.70: the dock decides whether this call still wants to start (it was ended hard in the meantime: sign-out, language change)
    if (ConferenceDock.state is DockState.Idle) return
    val dockGeneration = ConferenceDock.generation
    val dockInstance = ConferenceDock.claimInstance()
    // a re-entry starts from an empty audio container: the elements of the session that just ended must not linger
    clearElement(ConferenceDock.audioContainer)
    setConferenceLobbyVisible(lobbyPanel, false)
    callPanel.removeAll()
    callPanel.show()
    // V1.9.156: an EVENT room says, in the picture of everybody, while it is recorded or streamed (the server's packets only, see LiveKitRoomSession).
    val eventCaptureBanner = if (joinToken.eventId != null) EventCaptureBanner(callPanel).also { it.render(initialCaptureLive) } else null
    // V1.9.280: the question INSIDE an event room after a release was switched on (at most one dialog), and the way out for "Ablehnen" (assigned once
    // `performLeave` exists).
    var eventConsentDialog: InRoomConsentHandle? = null
    var eventConsentLeaveRef: () -> Unit = {}

    // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- every IConferenceService/
    // IConferenceRecordingService/IConferenceStreamingService call below targets the PARENT room's
    // id either way (see [ConferenceCallTarget] KDoc); `room` keeps its pre-Wave-6 meaning
    // throughout the rest of this function so the bulk of this function's body needs no further
    // change. `isBreakout`/`breakoutRoomId` are the two places behavior actually diverges.
    val room =
        when (target) {
            is ConferenceCallTarget.MainRoom -> target.room
            is ConferenceCallTarget.BreakoutRoom -> target.parentRoom
        }
    val isBreakout = target is ConferenceCallTarget.BreakoutRoom
    val breakoutRoomId = (target as? ConferenceCallTarget.BreakoutRoom)?.breakoutRoomId
    val breakoutLabel = (target as? ConferenceCallTarget.BreakoutRoom)?.label

    // Wave 2 "Aufzeichnung": captured BEFORE anything can prefix it, restored on every path back to
    // the Lobby -- see file KDoc "`document.title` prefix". Wave 4, D1: now a `var` -- a mid-call
    // rename ([titleEditButton] below) must update the base the "● " prefix builds on top of.
    // Re-entry while undocked (breakout hand-over, recall, resume) must not adopt the foreign route's title (nor its "● ")
    var baseDocumentTitle =
        if (ConferenceDock.isAttached) {
            document.title.removePrefix("● ")
        } else {
            listOfNotNull(resolvedAttributeText(tr("Videokonferenz")), Branding.title).joinToString(" – ")
        }

    val localMemberId = AppState.session?.memberId
    // D-item "moderator-only actions": a UX nicety over the server's own re-checked authority (see
    // file KDoc "Route/nav posture") -- compares the CALLER's own member id to the room's creator,
    // OR a global BOARD/ADMIN escalation, exactly matching `IConferenceService.endRoom`/
    // `.removeParticipant`'s server-side gate (see [IConferenceService] KDoc "Two-tier role model").
    // Wave 6 -- unconditionally `false` inside a breakout call: there is no breakout-room-scoped
    // moderator concept (see [network.lapis.cloud.shared.rpc.IConferenceBreakoutService] KDoc "No
    // breakout-room moderator"). Every moderating action (create/assign/recall breakout rooms, "Für
    // alle beenden", recording/streaming, guest access, rename) is only ever exercised from the MAIN
    // room -- a moderator physically inside a breakout room has no way to end the meeting or recall
    // without first clicking "Zurück zum Hauptraum". Deliberate V1 scope cut, stated here so a
    // reviewer does not mistake it for an oversight.
    val canModerate =
        !isBreakout &&
            conferenceIsModerator(
                localMemberId = localMemberId,
                creatorMemberId = room.createdByMemberId,
                isBoardOrAdmin = AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN),
            )

    // Raw DOM for the tile grid + screen-share stage: KVision renders through snabbdom, which
    // discards `<video>`/`<audio>` elements appended manually into a widget it later re-renders (see
    // this file's original plan). The fix, used throughout this function: grab each KVision `Div`
    // container's real element ONCE via `addAfterInsertHook`, then manage every child of THAT element
    // with plain `document.createElement`/`appendChild`/`removeChild` -- never call `removeAll()` or
    // re-render on `gridElement`/`stageElement` themselves. (V1.4.19: das Vertrauen darauf, dass
    // `gridElement`/`stageElement` nie ersetzt werden, war falsch -- ein Re-Render eines Vorfahren
    // ersetzt den Container, die insert-Hooks unten adoptieren deshalb den alten Inhalt.)
    val tiles = LinkedHashMap<String, ConferenceTileEntry>()
    // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt" -- identity -> homeserverUrl for
    // every CURRENTLY KNOWN guest participant, populated by `refreshGuestHomeservers` (a deliberate
    // new fetch: `listParticipants` is otherwise called nowhere in this client, the in-call roster
    // is built from `tiles`/LiveKit events, not from it). Drives both the roster badge (D11) and
    // the tile pill (D12).
    val guestHomeserverByIdentity = mutableMapOf<String, String>()
    // Security-audit fix -- see `scheduleGuestHomeserverRefresh` KDoc: coalesces a burst of
    // `onParticipantJoined` events (e.g. filling a room to the participant cap) into a single
    // trailing `refreshGuestHomeservers` call instead of one `listParticipants` RPC (itself fanning
    // out into an outbound LiveKit admin call) PER joining participant.
    var guestHomeserverRefreshJob: Job? = null
    var gridElement: HTMLElement? = null
    // V1.2.10 -- unread-chat-count/participant-count badge elements, grabbed once via
    // `addAfterInsertHook` on `chatToggleButton`/`rosterToggleButton` (see those buttons' own
    // declaration below) -- same "grab once, mutate forever" discipline as `gridElement`/
    // `stageElement` above. `null` until the buttons have actually mounted.
    var chatBadgeEl: HTMLElement? = null
    var rosterBadgeEl: HTMLElement? = null
    // Wave 4, D3: the two grid sub-containers -- created ONCE inside `gridDiv`'s own
    // `addAfterInsertHook` (see below), never recreated by `applyConferenceGridReflow`, same
    // "grab once, mutate forever" discipline as `gridElement`/`stageElement` themselves.
    var viewContainers: ConferenceViewContainers? = null
    // V1.9.115: the state of the switchable views (gallery / speaker / pinned / screen share) -- no DOM, see ConferenceViewController
    val viewController =
        ConferenceViewController(
            selfId = joinToken.identity,
            storedView = ConferenceViewStore.read(),
        )
    // V1.9.115: the screen share is a tile of its own (not in `tiles`: it is no person, no roster row); `null` while nobody shares
    var shareTile: ConferenceTileEntry? = null
    // V1.9.115: the pin button of a tile and a tap on a strip tile both end here (assigned once `applyConferenceGridReflow` exists)
    var pinHandler: (String) -> Unit = {}
    // Wave 4, D3: last time (epoch ms) each identity was reported as an active speaker -- updated on
    // EVERY `onActiveSpeakersChanged` push, but deliberately never itself triggers a reflow (see file
    // KDoc "D3" for why the periodic sweep, not this map's mutation, is the sole trigger).
    val lastSpokeAtMs = mutableMapOf<String, Long>()
    // V1.9.85: the active-speaker mark. A SEPARATE object -- it never reads or writes `lastSpokeAtMs` above, so a mark can never reorder
    // the grid (D3) or influence the choice of the floating window.
    val speakingMark = SpeakingMarkState()
    var speakingTickHandle: Int? = null
    var activeScreenShare: Pair<String, Track>? = null
    // V1.9.71: what the floating window needs of the foreign share (its element and the finished label), and the camera publications
    // whose requested quality it may lower (identity -> publication).
    var activeScreenShareVideo: org.w3c.dom.HTMLVideoElement? = null
    var activeScreenShareLabel: String = ""
    val remoteCameraPublications = mutableMapOf<String, TrackPublication>()
    // Wave 4, D10: replaces the Wave 1-3 ad-hoc `leftCall` boolean entirely -- see file KDoc "D10"
    // and [ConferenceConnectionState]/[conferenceConnectionReduce].
    var connectionState: ConferenceConnectionState = ConferenceConnectionState.Disconnected
    // V1.9.108: "stumm beitreten" (never in a breakout call, the room option belongs to the main room) -- a person who is not moderating
    // starts with the microphone off and can switch it on themselves. Only a client default: without the lock the server does not enforce it.
    var micEnabled = initialDevices.mic && !(!isBreakout && room.muteOnJoin && !canModerate)
    // V1.9.108: the state of the room's microphone policy as the server last said it, and what the OWN permission allows (the truth for the
    // mic button; seeded after connect and on every permission change).
    var roomMuteOnJoin = room.muteOnJoin
    var roomMayUnmute = room.participantsMayUnmute
    // V1.9.115: the view of recordings / streams as the server last said it (moderators set it in the "Moderation" disclosure)
    // Known limitation: the room's broadcast view is read once at join and refreshed only from this client's own RPC result; nothing pushes
    // a change made by another moderator, so this panel and the stream dialog's default layout can show a stale value until a rejoin.
    // Display-only: the server applies the stored value to the next recording.
    var roomBroadcastView = room.broadcastView
    // V1.9.120: join/leave tones. The room option as the server last said it (read at join; a change by ANOTHER moderator reaches a running
    // client only at its next join or reload -- nothing pushes it; the moderator who changes it sees it at once), the personal switch and the
    // dedup gate of this call. The player is the tab's single one (its audio context was created inside the join click).
    var roomJoinLeaveSounds = room.joinLeaveSounds
    // V1.9.127: reactions of the room as the server last said it (read at join; a moderator's switch reaches running clients as a moderation
    // packet, a lost packet is healed at the next join / reload).
    var roomReactionsEnabled = room.reactionsEnabled
    var reactionsEnabledSink: (Boolean) -> Unit = {}
    val joinLeaveSoundPlayer = ConferenceJoinLeaveSounds.player
    val joinLeaveSoundPreference = ConferenceJoinLeaveSounds.preference
    val joinLeaveSoundGate = PresenceSoundGate(clock = { window.performance.now() })
    var joinLeaveSwitchRow: JoinLeaveSoundSwitchRow? = null
    // an entry without a click of its own (automatic re-entry) is unlocked by the first gesture on the page
    ConferenceJoinLeaveSounds.unlockOnNextGesture()

    fun handlePresence(
        kind: PresenceSoundKind,
        event: PresenceEvent,
    ) {
        runCatching {
            val play =
                joinLeaveSoundGate.tryPlay(
                    kind = kind,
                    identity = event.identity,
                    localIdentity = joinToken.identity,
                    countBefore = event.countBefore,
                    countAfter = event.countAfter,
                    armed = event.armed,
                    reconnectingLocally = event.reconnectingLocally,
                    personalOn = joinLeaveSoundPreference.isOn(),
                    roomOn = roomJoinLeaveSounds,
                )
            if (play) {
                if (kind == PresenceSoundKind.JOIN) joinLeaveSoundPlayer.playJoin() else joinLeaveSoundPlayer.playLeave()
            }
        }
    }
    var microphonePermitted = true
    var moderationPanel: ConferenceModerationPanel? = null
    // V1.9.282 -- the guest screen share section of an EVENT room's moderation panel; the hook is called when a guest comes or goes or a share starts or stops
    var guestShareController: GuestShareController? = null
    var guestShareChanged: () -> Unit = {}
    var pauseToggleRef: () -> Unit = {}
    var toggleMicRef: () -> Unit = {}
    var cameraEnabled = initialDevices.camera
    var screenShareEnabled = false
    var chatOpen = false
    var unreadChatCount = 0

    // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- persistent, UNCONDITIONAL disclosure at the
    // very top of the call panel whenever this IS a breakout call. Design review verdict (locked
    // copy): built in the shape of `recordingDetailLine`/`streamDetailLine` (always-rendered
    // `text-muted small`), NEVER in the shape of `recordingBanner` (bordered box + "Verstanden"
    // button) -- an acked/dismissible banner would defeat the purpose the moment a participant
    // clicks it away and a recording starts on the main room five minutes later. Rendered
    // regardless of the main room's CURRENT recording/streaming state (a moderator could start
    // recording in Main AFTER some participants are already in a breakout, and those participants
    // have no other way to learn about it) -- see
    // [network.lapis.cloud.shared.rpc.IConferenceBreakoutService] KDoc
    // "DSGVO/transparency: breakout audio/video is NEVER captured by a main-room recording/stream".
    if (isBreakout) {
        callPanel.div(
            tr("Hinweis: Eine im Hauptraum laufende Aufzeichnung oder ein Live-Stream erfasst dieses Gespräch nicht."),
        ) { addCssClasses("text-muted small") }
    }

    // --- Title row + Wave 4 D1 inline rename (moderator-only) -------------------------------------
    // Container created HERE for correct DOM position (must render above the control bar); its
    // actual content is filled in further below by [renderTitleViewMode], once
    // [updateStatusBadgesAndTitle] exists for the rename's own document.title refresh -- see that
    // call site's own comment for why this two-step split is deliberate, not an oversight.
    // Wave 6: a breakout call's title carries the breakout room's own label, so a participant
    // switched between rooms always sees at a glance which one they are currently in.
    // Security audit follow-up (untrusted-text sanitization gaps): room.title is member-editable free text
    // (same category as room.title sanitized elsewhere in this file). Unlike a direct `.h2(room.title)` call,
    // this local var is invisible to the widget-text tripwire's regex (it only matches a raw DOTTED field
    // access immediately inside the widget call) but is later handed straight to `titleRow.h2(roomTitle)`
    // below -- sanitize once here, at the point of computation, so every downstream use stays safe.
    var roomTitle = sanitizeUntrustedI18nText(if (isBreakout) gettext("%1 – %2", room.title, breakoutLabel.orEmpty()) else room.title)
    val titleRow = callPanel.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap $CONFERENCE_TITLE_ROW_CLASS") }
    val roleLine =
        callPanel.div(
            when {
                isBreakout -> tr("Sie sind in einem Breakout-Raum.")
                canModerate -> tr("Sie sind Moderator dieser Besprechung.")
                else -> tr("Sie nehmen als Teilnehmer teil.")
            },
        ) { addCssClasses("text-muted small lapis-conference-config-row") }

    // Wave 4, D10: a calm, non-alarming status line for Connecting/Reconnecting -- see
    // [renderConnectionState] (declared further below, once every button it disables/enables
    // exists) and file KDoc "D10".
    val connectionStatusLine = callPanel.div { addCssClasses("text-muted small") }
    connectionStatusLine.hide()

    // --- Control bar (persistent, D5: never hover-only) -----------------------------------------
    // V1.2.10 -- mobil-optimierte Steuerleiste (UI/UX-Design-Team-Review 2026-08-26): feste
    // Icon-Reihenfolge (Mikro/Kamera/[Bildschirm]/Teilnehmende/Chat/Mehr/[Zurück]/Verlassen), fixe
    // untere Leiste in ALLEN Modi und Breiten (Ive: eine Leiste, kein Sonderfall pro Breite), Text
    // ab 768px unter dem Icon via `::after{content:attr(data-label)}` (theme.css) statt als
    // `Button.text`. `lapis-conference-controls-row` scopes theme.css's `.btn.active` active-state
    // ring to THIS row's toggle buttons (roster/chat/more) instead of leaking globally onto every
    // `.btn.active` on the page (e.g. the whiteboard toolbar's eraser/thin/thick buttons, which
    // toggle their own unrelated `.active` class -- see theme.css comment).
    //
    // V1.9.66 -- the bar never wraps any more (no `flex-wrap`): moderation (recording, live stream, end for everyone) is its own group
    // in the bar, and what does not fit moves into the "Mehr" sheet (see `ConferenceControlBar.kt`). The icon-only look stays in every
    // width (the "ab 768px"-label of the V1.2.10 review was never built, see theme.css).
    // A polite status line above the bar names a recording / stream that is changing state (moderator only).
    val actionStatusLine = callPanel.div { addCssClasses("small lapis-conference-action-status") }
    actionStatusLine.setAttribute("role", "status")
    actionStatusLine.setAttribute("aria-live", "polite")
    actionStatusLine.hide()
    // V1.9.158: ONE reason line for every unavailable moderator control (the record / stream buttons and their twins point to it through
    // `aria-describedby`). Calm text, no alert role, no error colour.
    val captureReasonLine = callPanel.div { addCssClasses("text-muted small lapis-conference-capture-reason") }
    captureReasonLine.id = ConferenceModerationGroup.CAPTURE_REASON_ID
    captureReasonLine.hide()
    // V1.9.280: "Zustimmung zur Aufzeichnung: N von M" -- the server sends the numbers to the moderators of an event room only (nobody else gets a
    // packet), so the line stays empty and hidden for everybody else.
    val consentCount = if (joinToken.eventId != null) EventCaptureModeratorCount(callPanel) else null
    // V1.9.108: what the person is told when a moderator mutes them / asks them to switch on -- a calm band above the control bar and two
    // live regions; never a focus change, never an error colour.
    val notices = ConferenceModerationNotices(callPanel)
    // V1.9.184 -- ONE bar, three zones (see RoomControlBar.kt): the settings gear alone at the start, the controls of the room in the centre,
    // the way out at the end. The dock around the bar is `position: sticky` (theme.css `.lapis-room-bar-dock`), no longer `fixed`: the bar
    // lives in the content area, so the sidebar can never cover it. The dock becomes the LAST child of the call panel further down (a
    // sticky box rests on the bottom edge of its parent only when nothing follows it); the "Mehr" sheet and the settings panel are its
    // siblings of the bar, anchored to the dock (`bottom: calc(100% + 4px)`).
    // The compatibility class `lapis-conference-controls-row` stays on the bar, so the many `.btn` rules of the bar (active state, badges,
    // `aria-busy`, focus ring) keep applying without rewriting twenty selectors.
    val barDock = callPanel.div(className = "lapis-room-bar-dock lapis-room-bar-dock--conference")
    val roomBar = RoomControlBar(barDock, "lapis-room-bar--conference lapis-conference-controls-row")
    val controlsRow: Div = roomBar.root
    val settingsButton = roomBar.start.conferenceSettingsButton()
    val centre: Div = roomBar.centre
    val micButton = centre.button("", icon = "fas fa-microphone", style = ButtonStyle.OUTLINESECONDARY)
    val cameraButton = centre.button("", icon = "fas fa-video", style = ButtonStyle.OUTLINESECONDARY)
    // V1.2.10 -- verschwindet vollständig auf Geräten ohne `getDisplayMedia` (iOS Safari) statt in
    // einen Fehler-Toast zu laufen, sobald angeklickt (Forstall, Design-Review V1.2.10).
    val screenShareButton =
        if (screenShareAvailable()) {
            centre.button("", icon = "fas fa-display", style = ButtonStyle.OUTLINESECONDARY)
        } else {
            null
        }
    // V1.9.184 -- order of the centre zone: devices | hand, reaction | panels | view | recording, stream | "Mehr". The click callbacks of
    // the moderation group are assigned once the handlers exist (a local function cannot be referenced before its declaration).
    var recordClick: () -> Unit = {}
    // forward reference: `refreshRecordingState` is declared after the click handlers (V1.9.158)
    var refreshRecordingStateRef: suspend () -> Unit = {}
    var streamClick: () -> Unit = {}
    var endForAllClick: () -> Unit = {}
    // V1.9.127 -- "Hand heben" (with the own place as a badge) and "Reaktion" (the menu of eight reactions). The raised hand is the
    // server-ordered queue of the MAIN room only: a breakout call has no such button (its LiveKit room is another one than the queue's).
    val divider2 = roomBar.divider(centre)
    val handControl = if (isBreakout) null else centre.conferenceHandControl()
    val reactButton = centre.conferenceReactButton()
    // V1.2.9 Vollbildmodus: Sichtbarkeits-Schalter für die Teilnehmerliste (D7) -- direkt vor chatToggleButton, damit beide
    // Overlay-Schienen-Schalter im Vollbild nebeneinander sitzen.
    val divider3 = roomBar.divider(centre)
    val rosterToggleButton = centre.button("", icon = "fas fa-users", style = ButtonStyle.OUTLINESECONDARY)
    val chatToggleButton = centre.button("", icon = "fas fa-comments", style = ButtonStyle.OUTLINESECONDARY)
    // V1.9.25 "Abstimmen im Konferenzraum" -- the panel and its toggle exist only for a member of the organization (the server decides
    // again); a guest or friend gets a one-line status instead (see `guestVoteLine`). The toggle is built by `conferenceVotingToggle`
    // (own file, no late hook) and stays hidden until the room is bound to a Sitzung.
    val votingMember = conferenceIsVotingMember(AppState.session)
    val votingToggle = if (votingMember) centre.conferenceVotingToggle() else null
    var voteController: ConferenceVotePollController? = null
    // V1.9.236 "Sitzungsmodus im Konferenzraum" -- the toggle next to "Abstimmen" (hidden until the server says there is a Sitzung for this
    // person), its panel and poll controller live in `ConferenceMeetingPanel.kt` / `ConferenceMeetingPollController.kt`; they are wired after the
    // vote controller below. The three forward references are assigned there.
    val meetingToggle = if (votingMember) centre.conferenceMeetingToggle() else null
    var meetingController: ConferenceMeetingPollController? = null
    var meetingPanelOpen = false
    var setMeetingPanelOpen: (Boolean) -> Unit = {}
    var meetingPaint: () -> Unit = {}
    // V1.9.238 -- "Jetzt abstimmen" in the Sitzung panel opens the voting panel (assigned below, once yieldMeetingSheet exists)
    var openVotingPanelFromMeeting: () -> Unit = {}
    // V1.9.304 "Raum-Umfragen" -- the toggle stays hidden until the server has answered once (an event or encounter room never answers), the panel
    // and the poll controller live in `ConferenceRoomPollPanel.kt` / `ConferenceRoomPollController.kt`; wired after the Sitzung panel below.
    val pollToggleButton = centre.conferencePollButton()
    pollToggleButton.hide()
    var pollController: ConferenceRoomPollController? = null
    var pollPanelOpen = false
    var setPollPanelOpen: (Boolean) -> Unit = {}
    var pollPaint: () -> Unit = {}
    // V1.2.10 -- Badge-DOM für Teilnehmer-/Ungelesen-Zähler, einmalig erzeugt (theme.css's
    // `.lapis-conference-controls-row .btn` trägt `position: relative`, damit dieses absolut
    // positionierte `<span>` sich an seinem Button ausrichtet). Sichtbarkeit/Inhalt werden
    // ausschließlich von `updateRosterToggleBadge`/`updateChatToggleBadge` gepflegt.
    rosterToggleButton.addAfterInsertHook { vnode ->
        val el = (vnode.elm as? HTMLElement) ?: return@addAfterInsertHook
        val badge = document.createElement("span") as HTMLElement
        badge.className = "lapis-conference-control-badge"
        el.appendChild(badge)
        rosterBadgeEl = badge
    }
    chatToggleButton.addAfterInsertHook { vnode ->
        val el = (vnode.elm as? HTMLElement) ?: return@addAfterInsertHook
        val badge = document.createElement("span") as HTMLElement
        badge.className = "lapis-conference-control-badge"
        el.appendChild(badge)
        chatBadgeEl = badge
    }
    // V1.9.115 -- "Ansicht": gallery / speaker large / pin a person / screen share large; opens a radio group above the bar. Symbol-only like
    // its neighbours (the accessible name carries the current view, see `viewControlsSink`).
    val divider4 = roomBar.divider(centre)
    val viewButton = centre.conferenceViewButton()
    val divider5 = roomBar.divider(centre)
    val moderation =
        centre.conferenceModerationGroup(
            canModerate = canModerate,
            onRecord = { recordClick() },
            onStream = { streamClick() },
        )
    if (moderation == null) divider5.hide()
    // V1.2.10 -- "Mehr"-Offenlegung (kein Popup-Menü, Tesler): Whiteboard/Notizen sowie die
    // Einrichtungs-Zeilen (Gastzugang/Sitzung/Breakout) wandern ins `moreSheet` weiter unten.
    val divider6 = roomBar.divider(centre)
    val moreToggleButton = centre.button("", icon = "fas fa-ellipsis", style = ButtonStyle.OUTLINESECONDARY)
    // V1.9.66 -- state signs on "Mehr" while a recording / stream runs whose control sits inside the sheet (● recording, ◆ stream).
    val moreBadge = moreToggleButton.span(className = "lapis-conference-control-badge")
    moreBadge.setAttribute("aria-hidden", "true")
    // V1.9.72 -- exit group (end zone): [Zurück zum Hauptraum] (breakout only) [Für alle beenden] (moderator, main room only) [Verlassen].
    // "Verlassen" is always the last control; 12 px between the controls (theme.css `--exit`), no divider inside the group. The
    // confirmation dialog (`endRoomConfirmDialog`: focus on "Abbrechen", fires once) is the slip protection for "Für alle beenden",
    // not the distance -- on explicit request of the project owner, reversing the V1.9.66 rule (see ui-ux-guideline.adoc, V1.9.72).
    //
    // Wave 6: inside a breakout room, "Zurück zum Hauptraum" is the everyday, low-stakes, FREQUENT action and reads as the confident
    // default (PRIMARY); "Besprechung ganz verlassen" is the rarer, heavier one -- a deliberate INVERSION of the main room's own
    // button-weight convention, where "Verlassen" alone is the everyday action. Flagged explicitly here so a future reviewer does not
    // "fix" this back to match the main room by reflex (design review verdict).
    // V1.2.10 -- `DANGER` (gefüllt) for "Verlassen" vs `OUTLINEDANGER` for "Für alle beenden": two near-identical destructive actions
    // must never look the same (Tesler, Design-Review V1.2.10 F3). The click handlers of back / leave are attached further down.
    val exitGroup =
        roomBar.end.conferenceExitGroup(
            canEndForAll = canModerate && !isBreakout,
            isBreakout = isBreakout,
            onEndForAll = { endForAllClick() },
        )
    val backToMainButton = exitGroup.backButton
    val leaveButton = exitGroup.leaveButton

    // V1.2.10 -- "Mehr"-Blatt, DOM-Position direkt nach controlsRow. Bleibt nach jedem Klick offen
    // (Tesler: Offenlegung, kein Popup, das sich beim Auswählen sofort wieder schließt).
    val moreSheet = barDock.vPanel(spacing = 8) { addCssClasses("lapis-conference-more-sheet") }
    moreSheet.hide()
    // V1.9.184 -- the settings panel: the device block (microphone, camera, speaker, noise suppression, tones) that used to stand in the
    // "Mehr" sheet now opens from the gear at the start of the bar. Anchored to the left edge of the dock, the "Mehr" sheet hangs on the
    // right; the two never stand open together (`conferencePanelReduce`).
    val settingsSheet = barDock.vPanel(spacing = 8) { addCssClasses("lapis-conference-settings-sheet") }
    wireSettingsSheet(settingsButton, settingsSheet)
    settingsSheet.hide()

    // V1.9.66 -- labelled twins of the bar controls that do not fit (R58: the sheet has room, so the words stand there). A click on a
    // twin clicks the (hidden) primary control, so there is exactly one handler per action. Shown by `ConferenceControlsOverflow`.
    // V1.9.158: an EVENT room (the server says so in the DTO) has no guest access / invitation / session binding / rename of its own, and a
    // moderator is told why recording / streaming is not possible instead of meeting a refusal after the click. `eventCapture` is the local
    // copy: a start that the server refuses as blocked corrects it (the instance switch can change while the room is open).
    var eventCapture = room.eventCapture
    val setupRows = conferenceSetupRowsVisible(room.eventCapture)
    // rows that do not exist for this room are built into a detached host: every later reference stays valid, nothing is rendered
    val setupHost: Container = if (setupRows) moreSheet else Div()

    val barTwinSection = moreSheet.vPanel(spacing = 4) { addCssClasses("lapis-conference-bar-twins") }
    barTwinSection.hide()

    fun twin(
        primary: Button?,
        build: (Container) -> Button,
    ): Button? {
        if (primary == null) return null
        val result = build(barTwinSection)
        result.hide()
        result.onClick { primary.getElement()?.click() }
        return result
    }
    // V1.9.184 -- the last things a narrow bar gives up (overflow order END_FOR_ALL, gear, camera, microphone): their twins stand in the sheet
    // too. The gear's twin opens the settings panel through the primary control, like every other twin.
    val settingsTwin = twin(settingsButton) { it.actionButton(ActionIcon.SETTINGS, tr("Einstellungen")) }
    val micTwin = twin(micButton) { it.actionButton(ActionIcon.MICROPHONE, tr("Mikrofon")) }
    val cameraTwin = twin(cameraButton) { it.actionButton(ActionIcon.CAMERA, tr("Kamera")) }
    val screenTwin = twin(screenShareButton) { it.button(tr("Bildschirm teilen"), style = ButtonStyle.OUTLINESECONDARY) }
    val recordTwin = twin(moderation?.recordButton) { it.actionButton(ActionIcon.RECORD, tr("Aufzeichnung starten")) }
    val streamTwin = twin(moderation?.streamButton) { it.actionButton(ActionIcon.BROADCAST, tr("Live-Stream starten …")) }
    // V1.9.115 -- the twin of "Ansicht" opens the very same radio group (popover) through the primary control, like every other twin
    val viewTwin = twin(viewButton) { it.actionButton(ActionIcon.VIEW_GALLERY, tr("Ansicht")) }
    val reactTwin = twin(reactButton) { it.actionButton(ActionIcon.REACT, tr("Reaktion")) }
    val rosterTwin = twin(rosterToggleButton) { it.actionButton(ActionIcon.PEOPLE, tr("Teilnehmende")) }
    val voteTwin = twin(votingToggle?.button) { it.button(tr("Abstimmen"), style = ButtonStyle.OUTLINESECONDARY) }
    val meetingTwin = twin(meetingToggle?.button) { it.button(tr("Sitzungsmodus"), style = ButtonStyle.OUTLINESECONDARY) }
    val pollTwin = twin(pollToggleButton) { it.button(tr("Umfrage"), style = ButtonStyle.OUTLINESECONDARY) }
    // V1.9.72 -- "Für alle beenden" moves into the sheet LAST (overflow order) and stands LAST in it, set apart by a rule and the danger
    // colour (theme.css `.lapis-conference-twin-end`); its click goes through the primary control, so there is one confirmation path.
    val endTwin = twin(exitGroup.endButton) { it.conferenceEndForAllTwin() }

    // V1.9.66 -- pause / resume of a running live stream: rare actions, so they live in the sheet (start and stop are the bar's
    // toggle). The block is not a `lapis-conference-config-row`, so it survives the fullscreen mode like the device group.
    val streamSheetSection = moreSheet.vPanel(spacing = 4) { addCssClasses("lapis-conference-stream-sheet") }
    streamSheetSection.hide()
    var streamPauseButton: Button? = null
    var streamResumeButton: Button? = null
    if (canModerate) {
        streamSheetSection.div(tr("Live-Stream")) { addCssClasses("text-muted small") }
        streamPauseButton = streamSheetSection.button(tr("Stream unterbrechen"), style = ButtonStyle.OUTLINEWARNING)
        streamResumeButton = streamSheetSection.button(tr("Stream fortsetzen"), style = ButtonStyle.WARNING)
        streamPauseButton.hide()
        streamResumeButton.hide()
    }

    // V1.0 Videokonferenzen, Wave 7 "Whiteboard" -- V1.2.10: wandert aus controlsRow ins Mehr-Blatt,
    // MIT Text (volle Breite, linksbündig -- Norman: irgendwo müssen die Wörter stehen). Gate
    // unverändert `!isBreakout`, same as `canModerate`/`pollInFlightRecordingStatus` above.
    // Every IConferenceWhiteboardService RPC below is keyed on `room.id` -- the PARENT room's id,
    // never a breakout room's own id (see this function's own top-of-function comment on `room`) --
    // and `requireOpenParticipation` on the server checks that id against ConferenceParticipationTable,
    // which a breakout participant still satisfies for the MAIN room. Without this gate, participants
    // physically inside DIFFERENT breakout rooms (or back in the main room) would silently share and
    // mutate the exact same server-side whiteboard bucket despite only ever seeing each other's LIVE
    // strokes if co-located in the same breakout room. No breakout-room-scoped whiteboard exists in V1
    // (deliberate scope cut, mirrors Wave 6's "No breakout-room moderator").
    val whiteboardToggleButton =
        if (!isBreakout) {
            val btn = moreSheet.button(tr("Whiteboard"), icon = "fas fa-chalkboard", style = ButtonStyle.OUTLINESECONDARY)
            // Bug fix (live user report -- device-selection panel and everything else in `moreSheet`
            // after this button silently missing from the DOM): `addCssClass` (singular) treats its
            // whole string argument as ONE literal CSS token and hands it straight to the DOM's
            // `classList.add`, which throws `InvalidCharacterError` for a space-containing token --
            // see `CssClasses.kt`'s own KDoc for the exact same mistake, already fixed at nine other
            // call sites. This uncaught exception, thrown synchronously mid-way through building
            // `moreSheet`'s children, desynced snabbdom's insertion state for every sibling
            // constructed afterward (confirmed live via direct DOM inspection: `deviceGroup`,
            // `guestAccessRow`, `meetingBindingRow`, `breakoutOverviewPanel` never appeared, and an
            // unrelated `moderatorRow` button ended up misplaced as `moreSheet`'s own child). Use the
            // safe multi-class helper instead.
            btn.addCssClasses("w-100 text-start")
            btn
        } else {
            null
        }
    // V1.0 Videokonferenzen, Wave 8 "Geteilte Notizen" -- V1.2.10: same move as whiteboardToggleButton
    // immediately above, same `!isBreakout` gate and reasoning (Wave 7's own audited "breakout
    // whiteboard bleeds into main room" fix, task-list item #42 -- see ConferenceNotesController
    // KDoc / IConferenceNotesService KDoc for why this closes off, by construction, the same class
    // of bug for notes). No breakout-room-scoped notes exist in V1.
    val notesToggleButton =
        if (!isBreakout) {
            val btn = moreSheet.button(tr("Notizen"), icon = "fas fa-note-sticky", style = ButtonStyle.OUTLINESECONDARY)
            // Same `addCssClass` -> `addCssClasses` fix as `whiteboardToggleButton` immediately above,
            // same root cause -- see that call site's comment.
            btn.addCssClasses("w-100 text-start")
            btn
        } else {
            null
        }

    // V1.9.133 -- "Timer" (moderators only, main room only: `canModerate` is already `false` in a breakout). Same placement and same
    // `addCssClasses` discipline as the two buttons above; the pill opens the same dialog (also in full screen, where this button is hidden).
    val timerToggleButton =
        if (canModerate) {
            val btn = moreSheet.button(tr("Timer"), icon = "fas fa-stopwatch", style = ButtonStyle.OUTLINESECONDARY)
            btn.addCssClasses("w-100 text-start")
            btn
        } else {
            null
        }

    // V1.4.23 Videokonferenz-Hintergrundeffekte -- EINGEKLAPPTE Zeile im "Mehr"-Blatt, DOM-Position
    // exakt "nach Whiteboard/Notizen, vor Geräte" (Jobs-Ruling K1: die Schublade wächst durch dieses
    // Feature nicht). Zustand steht im TEXT des Knopfes (Tesler: kein unsichtbarer Modus). Die Gruppe
    // trägt bewusst NICHT `lapis-conference-config-row` (wie `deviceGroup`) und überlebt so den
    // Vollbildmodus; deshalb bleibt der "Mehr"-Knopf im Vollbild sichtbar, solange der Abschnitt
    // unterstützt wird (siehe `applyPanelVisibility()`). Aufbau/Attribute/Tastatur: siehe
    // `ConferenceBackgroundSection`. `onBackgroundSelect` wird erst NACH dem Controller zugewiesen
    // (Kotlin: keine Vorwärtsreferenz auf eine später deklarierte lokale Variable).
    var onBackgroundSelect: (ConferenceBackgroundChoice) -> Unit = {}
    // V1.9.4 -- gleiches Vorwärtsreferenz-Muster wie `onBackgroundSelect` oben: Upload/Löschen
    // brauchen `backgroundController` (RPC-Abgleich, Zustandsuebergang), die erst weiter unten
    // gebaut wird.
    var onBackgroundUploadFile: (File) -> Unit = {}
    var onBackgroundDeleteCustom: (String) -> Unit = {}
    // V1.4.23, Audit-Befund M5: EINMAL ermittelt und an Abschnitt UND Controller gereicht -- drei Zustände
    // (verfügbar / Browser-Gerät nicht unterstützt / in der App noch nicht unterstützt), siehe
    // `ConferenceBackgroundAvailability`.
    val backgroundAvailability = conferenceBackgroundAvailabilityInThisBrowser()
    // V1.9.4 F1 -- nur ein volles Mitglied darf eigene Bilder HOCHLADEN (Anzeigen/Löschen bleiben
    // für jeden Status möglich, siehe MemberStatusSets.CUSTOM_BACKGROUND_UPLOAD_ELIGIBLE KDoc).
    val backgroundUploadEligible = AppState.session?.status in MemberStatusSets.CUSTOM_BACKGROUND_UPLOAD_ELIGIBLE
    val backgroundSection =
        ConferenceBackgroundSection(
            parent = moreSheet,
            availability = backgroundAvailability,
            onSelect = { choice -> onBackgroundSelect(choice) },
            onUploadFile = { file -> onBackgroundUploadFile(file) },
            onDeleteCustom = { imageId -> onBackgroundDeleteCustom(imageId) },
            uploadEligible = backgroundUploadEligible,
        )

    // V1.9.129 "Video-Overlays" -- EINGEKLAPPTE Zeile direkt NACH dem Hintergrund-Abschnitt und VOR der Rauschunterdrückung (DOM-Reihenfolge im
    // `moreSheet`). Ist die Option für diese Instanz aus (`joinToken.videoOverlaysOffered == false`, immer auch für Gäste), wird NICHTS gebaut --
    // kein Knoten im DOM. Die Vorschau hängt über eine Brücke am lokalen Kamera-Track, der erst weiter unten deklariert wird (Vorwärtsreferenz).
    var onOverlayChange: (VideoOverlaySettings) -> Unit = {}
    val overlayPreviewBridge =
        object : OverlayPreviewHost {
            var delegate: OverlayPreviewHost? = null

            override fun cameraOn(): Boolean = delegate?.cameraOn() ?: false

            override fun attachPreview(video: HTMLVideoElement): Boolean = delegate?.attachPreview(video) ?: false

            override fun detachPreview(video: HTMLVideoElement) {
                delegate?.detachPreview(video)
            }

            override fun drawStaticScene(canvas: HTMLCanvasElement) {
                delegate?.drawStaticScene(canvas)
            }
        }
    val overlaySection =
        ConferenceVideoOverlaySection(
            parent = moreSheet,
            offered = joinToken.videoOverlaysOffered,
            availability = backgroundAvailability,
            onChange = { settings -> onOverlayChange(settings) },
            previewHost = overlayPreviewBridge,
        )

    // V1.9.142 "Kamera-Filter" -- EINGEKLAPPTE Zeile direkt NACH den Overlays und VOR der Rauschunterdrückung. V1.9.257: Der Filter läuft rein lokal
    // im Browser und wird ALLEN Teilnehmern angeboten (Mitglied, Freund, Gast, Gast ohne Konto) -- es gibt keine Rollenabfrage mehr. Die Overlays
    // (`videoOverlaysOffered`, für Gäste aus) und das Hochladen (Mitgliedern vorbehalten) behalten ihre eigenen Abfragen unverändert.
    // Dieselben Vorwärtsreferenzen wie oben: Controller und Stufe entstehen weiter unten, am Hintergrund-Controller.
    var onCameraFilterSlider: ((CameraFilterSettings) -> CameraFilterSettings) -> Unit = {}
    var onCameraFilterToggle: (Boolean) -> Unit = {}
    var onCameraFilterReset: () -> Unit = {}
    var onCameraFilterRetry: () -> Unit = {}
    val cameraFilterPreviewBridge =
        object : OverlayPreviewHost {
            var delegate: OverlayPreviewHost? = null

            override fun cameraOn(): Boolean = delegate?.cameraOn() ?: false

            override fun attachPreview(video: HTMLVideoElement): Boolean = delegate?.attachPreview(video) ?: false

            override fun detachPreview(video: HTMLVideoElement) {
                delegate?.detachPreview(video)
            }

            override fun drawStaticScene(canvas: HTMLCanvasElement) = Unit
        }
    val cameraFilterSection =
        ConferenceCameraFilterSection(
            parent = moreSheet,
            offered = true,
            availability = backgroundAvailability,
            stageAvailable = cameraFilterStageSupportedInThisBrowser(),
            onSlider = { change -> onCameraFilterSlider(change) },
            onToggle = { on -> onCameraFilterToggle(on) },
            onResetAll = { onCameraFilterReset() },
            onRetrySmoothing = { onCameraFilterRetry() },
            previewHost = cameraFilterPreviewBridge,
        )

    // V1.2.10 -- statische a11y-Labels (title/aria-label/data-label) für Buttons, deren Text sich
    // NIE ändert -- Kare/Norman-Regel: Handlungsknöpfe (mic/camera/screenShare/leave/backToMain)
    // bekommen KEIN `aria-pressed`; Ansichtsschalter (roster/chat/more/whiteboard/notes) bekommen
    // zusätzlich `aria-pressed`, gesetzt dynamisch in `applyPanelVisibility()`.
    //
    // Bug fix (live user report, GitHub #1 follow-up -- "Mehr-Button hat kein Tooltip, Geräteauswahl
    // nicht auffindbar"): calling these HERE, once, at construction time, turned out to be
    // unreliable for icon-only buttons in this control row -- confirmed live (real browser, not just
    // this comment's own assumption) that `screenShareButton`/`moreToggleButton`/`leaveButton` ended
    // up with NO `aria-label`/`title`/`data-label` in the actual DOM despite this call, while
    // `fullscreenButton` (same helper, same idiom) reliably works -- the one structural difference
    // being that `fullscreenButton`'s label is re-applied on EVERY `applyPanelVisibility()` call
    // (see below), not just once here. `setStaticA11yLabel`'s own `addAfterInsertHook` fallback is
    // documented to fire only once per element instance (Stolperfalle 8, see the fullscreen call
    // site's own comment) -- if that specific vnode instance never actually mounts (e.g. discarded
    // by an intervening re-render before the hook fires), nothing ever retries it. Moved into
    // `applyPanelVisibility()`, called there on every invocation instead of once here, so a later
    // call's `getElement()` gets a fresh chance regardless of what happened to any earlier one --
    // exactly the same reasoning `fullscreenButton`'s own comment already gives, generalized to
    // every other icon-only button in this row.

    // D5/D6 (V1.9.66) were REVERSED on explicit request in V1.9.72: "end for everyone" sits in the exit group directly before "Verlassen"
    // (see the exit group's declaration above). It is not built at all for a plain participant (and never inside a breakout call:
    // `canModerate` is `false` there), same "don't tease an action the server will reject" posture `AuctionScreen.kt`'s own ADMIN-only
    // Verwaltung panel documents; the server still decides. Recording and live stream are the moderation group's two controls; their availability is shown/hidden by
    // [refreshRecordingState]/[refreshStreamState] (D11), pause/resume of a stream sit in the "Mehr" sheet.
    val endButton = exitGroup.endButton

    // --- Recording + streaming indicator/controls (Wave 2 "Aufzeichnung" + Wave 3 "Externes
    // Streaming", see file KDoc for the full D-item list) -- chrome-level, built right after the
    // moderator row and BEFORE the screen-share stage / video grid, so a layout-mode switch can
    // never make either badge disappear (design review D1, reconfirmed Wave 3). Everything here
    // must be declared BEFORE `session = LiveKitRoomSession(...)` below, since
    // `onRecordingStatusChanged` closes over it (Wave 3: now purely as a REFRESH TRIGGER, see
    // [onMediaStatusPush] and file KDoc "D8") -- see file KDoc's own reasoning on local-declaration
    // ordering; conversely `leaveButton`'s real DOM element (already built above, in the control
    // bar) is used instead of the `session`-dependent leave flow (declared further down) for
    // exactly the same reason, see [bannerLeaveButton]/[streamBannerLeaveButton] below.
    var recordingAvailable = false
    var activeRecordingDto: ConferenceRecordingDto? = null
    var recordingBannerAcknowledged = false

    var streamingAvailable = false
    var streamMaxDestinations = 3
    var activeStreamDto: ConferenceStreamDto? = null
    var streamBannerAcknowledged = false

    // V1.9.66: the status line above the bar names a recording / stream that is changing state ("wird beendet …"); the control itself
    // shows the busy state (disabled + aria-busy + spinner). Errors stay toasts (guarded {}), as before. Moderator only.
    var lastActionStatus = ""

    // V1.9.158: the reason an event room blocks recording / streaming (moderators only, `null` otherwise) and the one line that shows it.
    fun captureBlockedReason(): String? =
        when {
            !canModerate -> null
            // V1.9.254: while the room is paused nothing is started -- the reason is shown instead of a click that the server would refuse
            conferenceEventCaptureBlockedReason(eventCapture) != null -> conferenceEventCaptureBlockedReason(eventCapture)
            // V1.9.280: the room is open for a recording, but not everybody in it has agreed yet (numbers only)
            eventCapture == ConferenceEventCaptureState.EVENT_ROOM_CAPTURE_AVAILABLE &&
                activeRecordingDto == null &&
                activeStreamDto == null &&
                eventCaptureStartBlockedReason(consentCount?.current) != null -> eventCaptureStartBlockedReason(consentCount?.current)
            clientRoomPauseScope(activeRecordingDto, activeStreamDto) != null -> roomPausedStartReason()
            else -> null
        }

    fun updateCaptureReasonLine() {
        val reason = captureBlockedReason()
        val controlShown = moderation?.let { it.recordButton.visible || it.streamButton.visible } == true
        if (reason != null && controlShown) {
            if (captureReasonLine.content != reason) captureReasonLine.content = reason
            captureReasonLine.show()
        } else {
            captureReasonLine.hide()
        }
    }

    // the twin in the "Mehr" sheet mirrors the unavailable state of its primary control (and clicks it, where the handler swallows the click)
    fun mirrorUnavailable(
        twin: Button?,
        view: ConferenceToggleView,
    ) {
        twin ?: return
        if (view.unavailableReason != null) {
            twin.addCssClass("disabled")
            twin.setAttribute("aria-disabled", "true")
            twin.setAttribute("aria-describedby", ConferenceModerationGroup.CAPTURE_REASON_ID)
        } else {
            twin.removeCssClass("disabled")
            if (twin.getAttribute("aria-disabled") != null) twin.removeAttribute("aria-disabled")
            if (twin.getAttribute("aria-describedby") != null) twin.removeAttribute("aria-describedby")
        }
        updateCaptureReasonLine()
    }

    fun updateActionStatusLine() {
        val text = moderation?.progressTexts?.joinToString(" · ").orEmpty()
        if (text == lastActionStatus) return
        lastActionStatus = text
        if (text.isEmpty()) {
            actionStatusLine.hide()
        } else {
            actionStatusLine.content = text
            actionStatusLine.show()
        }
    }

    // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt" -- design review D1/D3: its OWN,
    // third spatially separate control row (never a checkbox -- D1 rejects the plan's checkbox
    // proposal: no precedent in this client for a checkbox that fires a server mutation on change,
    // and it would force an optimistic-UI violation this file's own "only update UI state once the
    // guarded {} call's result confirms success" rule forbids). Built UNCONDITIONALLY -- the status
    // badge is visible to every participant (D3: an ordinary ACTIVE member deserves to know the room
    // is open to another organization's members too); only the buttons are moderator-gated.
    // V1.3.x Geräteauswahl (GitHub Issue #2) -- Mikrofon/Kamera/Lautsprecher-Auswahl WÄHREND eines
    // aktiven Calls, im bestehenden `moreSheet`. Bewusst KEIN `lapis-conference-config-row` -- diese
    // Gruppe soll den Vollbildmodus ÜBERLEBEN (Jobs' Review-Korrektur der eigenen V1.2.10-Regel "im
    // Vollbild ist das Mehr-Blatt inhaltsleer" -- ein aktiver Call verliert im Vollbild NIE die
    // Möglichkeit, das Mikrofon zu wechseln, siehe `applyPanelVisibility()` weiter unten). Platzierung
    // VOR `guestAccessRow` -- dazwischen wird `moreSheet` an keiner Stelle bestückt, DOM-Reihenfolge
    // bleibt also exakt "nach den Whiteboard/Notizen-Knöpfen, vor den Einrichtungs-Zeilen".
    // Live user report, GitHub #2 follow-up ("keine Geräteauswahl sichtbar") -- the actual crash that
    // hid this whole group (and every sibling after it: `guestAccessRow`/`meetingBindingRow`/
    // `breakoutOverviewPanel`) was the pre-existing `addCssClass("w-100 text-start")` (singular) calls
    // on `whiteboardToggleButton`/`notesToggleButton` further up in `moreSheet` -- see their own fix
    // comments. `options = emptyList()` here was NOT the cause (confirmed live: the crash still
    // reproduced identically after seeding a placeholder option, until the real `addCssClass` call
    // sites were fixed) -- kept anyway as a harmless, arguably better UX than an empty dropdown while
    // `refreshDeviceOptions()` (below) has not yet run its first enumeration.
    val loadingPlaceholder = listOf("" to tr("Wird geladen …"))
    val deviceGroup = settingsSheet.vPanel(spacing = 6) { addCssClasses("lapis-conference-device-group") }
    deviceGroup.div(tr("Geräte:")) { addCssClasses("text-muted small") }
    // V1.9.169 -- without browser permission the selects used to vanish; this block (explanation + one button) sits ABOVE them. It
    // depends on the browser's state only, never on the role. `refreshDeviceOptions` (below) renders it; `refreshForPermission` bridges
    // the forward reference (the row is built before `refreshDeviceOptions` is declared).
    val devicePermissionProvider: DevicePermissionProvider = BrowserDevicePermissionProvider()
    var refreshForPermission: suspend () -> Unit = {}
    var focusMicSelectForPermission: () -> Unit = {}
    val devicePermissionRow =
        ConferenceDevicePermissionRow(
            deviceGroup,
            devicePermissionProvider,
            onAccessChanged = { refreshForPermission() },
            focusMicSelect = { focusMicSelectForPermission() },
        )
    val micDeviceSelect = deviceGroup.select(options = loadingPlaceholder, value = "", label = tr("Mikrofon"))

    // V1.9.114 -- optionale Rauschunterdrückung des eigenen Mikrofons (RNNoise, nur in diesem Browser): EINE Zeile direkt unter der Mikrofonauswahl,
    // kein Aufklapper, kein Regler. Der Controller hält Zustand, Merkwert und Rückfall (siehe ConferenceNoiseSuppressionController); `session` ist
    // hier noch nicht deklariert, die Kette wird deshalb über einen Zeiger geholt, der unten nach `lateinit var session` gesetzt wird.
    var noiseChainProvider: () -> NoiseSuppressionChain? = { null }
    val noiseSuppressionController =
        ConferenceNoiseSuppressionController(
            preference = NoiseSuppressionWarmup.preference,
            chain = { noiseChainProvider() },
            capability = ::noiseSuppressionSupportInThisBrowser,
            // V1.9.124: the organisation's default (from the join token); the pulpit of the encounter room never gets one
            instanceDefault = joinToken.noiseSuppressionDefault,
        )
    NoiseSuppressionSwitchRow(deviceGroup, noiseSuppressionController)
    // V1.9.120 -- personal switch of the join/leave tones, directly below the noise suppression (a sound setting of the same kind).
    joinLeaveSwitchRow =
        JoinLeaveSoundSwitchRow(
            deviceGroup,
            joinLeaveSoundPreference,
            joinLeaveSoundPlayer,
            roomEnabled = { roomJoinLeaveSounds },
        )
    // V1.9.133 -- personal switch of the timer gong (no timer in a breakout call, so no switch there either)
    if (!isBreakout) TimerGongSwitchRow(deviceGroup, ConferenceTimerGong.preference, joinLeaveSoundPlayer)
    val cameraDeviceSelect = deviceGroup.select(options = loadingPlaceholder, value = "", label = tr("Kamera"))
    // V1.3.x -- Lautsprecherauswahl nur, wenn der Browser `HTMLMediaElement.setSinkId` überhaupt
    // unterstützt (Safari nicht) -- Feature-Detection-Disziplin wie bei `screenShareButton`.
    val speakerDeviceSelect: Select? =
        if (sinkIdApiAvailable()) {
            deviceGroup.select(options = loadingPlaceholder, value = "", label = tr("Lautsprecher"))
        } else {
            null
        }

    // Verhindert, dass ein `MediaDevicesChanged`-Hotplug-Sturm eine Neuenumeration mitten in einer
    // bereits laufenden anstößt, UND (kombiniert mit dem Fokus-Check in `refreshDeviceOptions`)
    // verschiebt einen Hotplug-getriebenen Refresh, solange der Nutzer gerade eines der drei Dropdowns
    // offen/fokussiert hat (Tesler: ein sich unter der Maus verändendes Dropdown ist ein Slip).
    // V1.9.169 -- a refresh requested (by the access button) while another one runs is not dropped but repeated once afterwards
    val deviceRefreshGate = DeviceRefreshGate()
    // Reentrancy-Guard: verhindert, dass eine PROGRAMMATISCHE `select.value = x`-Zuweisung (initiale
    // Vorauswahl in `refreshDeviceOptions`, Revert nach einem fehlgeschlagenen Wechsel, oder das
    // Nachziehen der Auswahl aus `onActiveDeviceChanged`) denselben `select.subscribe {}`-Handler
    // erneut auslöst -- verifiziert gegen KVision 9.6.0s `SelectInput.value`-Setter
    // (`kvision/src/jsMain/kotlin/io/kvision/form/select/SelectInput.kt`): JEDE Zuweisung an `value`,
    // ob nutzergetrieben oder programmatisch, ruft `observers.forEach { ob -> ob(it) }` auf -- es gibt
    // KEINEN eingebauten Unterschied zwischen beiden Auslösern (Stolperfalle 2 des Plans, vor der
    // Implementierung anhand der KVision-Quelle bestätigt statt nur vermutet).
    var applyingProgrammaticDeviceValue = false

    // V1.2.10 -- Empfänger `moreSheet` statt `callPanel` (Plan Abschnitt 3.8): Einrichtungs-Zeilen
    // wandern ins "Mehr"-Blatt. `lapis-conference-config-row` bleibt unverändert für die
    // Vollbild-Ausblendlogik (`applyPanelVisibility()`), die Klasse ist von der Umhängung unberührt.
    if (!setupRows && canModerate) {
        moreSheet.div(tr("Gäste und Einladungen verwalten Sie bei Veranstaltungen auf der Veranstaltungsseite.")) {
            addCssClasses("text-muted small lapis-conference-config-row")
        }
    }
    val guestAccessRow = setupHost.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap lapis-conference-config-row") }
    guestAccessRow.div(tr("Gastzugang:")) { addCssClasses("text-muted small") }
    var guestAccessOpen = room.allowFederationGuests
    val guestAccessBadge = guestAccessRow.statusBadge("", "secondary")
    var guestAccessToggleButton: Button? = null
    var guestAccessInviteButton: Button? = null

    fun updateGuestAccessUi() {
        guestAccessBadge.content = if (guestAccessOpen) tr("Gäste und Freunde zugelassen") else tr("Nur Mitglieder")
        guestAccessBadge.removeCssClass("text-bg-secondary")
        guestAccessBadge.removeCssClass("text-bg-info")
        guestAccessBadge.addCssClass(if (guestAccessOpen) "text-bg-info" else "text-bg-secondary")
        guestAccessToggleButton?.text = if (guestAccessOpen) tr("Gastzugang beenden") else tr("Gäste und Freunde zulassen")
        guestAccessToggleButton?.removeCssClass("btn-warning")
        guestAccessToggleButton?.removeCssClass("btn-outline-danger")
        guestAccessToggleButton?.addCssClass(if (guestAccessOpen) "btn-outline-danger" else "btn-warning")
        if (guestAccessOpen) guestAccessInviteButton?.show() else guestAccessInviteButton?.hide()
    }
    updateGuestAccessUi()

    if (canModerate) {
        // V1.9.126: must keep `lapis-conference-config-row` so full-screen hides it (applyPanelVisibility()).
        setupHost.div(conferenceGuestAccessHelpText()) { addCssClasses("text-muted small lapis-conference-config-row") }
        val toggleButton = guestAccessRow.button("", style = ButtonStyle.WARNING)
        guestAccessToggleButton = toggleButton
        val inviteButton = guestAccessRow.button(tr("Einladung kopieren"), style = ButtonStyle.OUTLINESECONDARY)
        inviteButton.addCssClass("btn-sm")
        guestAccessInviteButton = inviteButton
        updateGuestAccessUi()

        fun applyGuestAccess(newValue: Boolean) {
            toggleButton.disabled = true
            AppScope.launch {
                val result = guarded { rpcService<IConferenceService>().setRoomGuestAccess(room.id, newValue) }
                toggleButton.disabled = false
                // Rule: only update UI state once the guarded {} call's result confirms success --
                // never optimistically before the RPC resolves (same discipline the recording/
                // streaming buttons already follow, see file KDoc).
                if (result != null) {
                    guestAccessOpen = result.allowFederationGuests
                    updateGuestAccessUi()
                    notifySuccess(if (guestAccessOpen) tr("Gastzugang aktiviert.") else tr("Gastzugang beendet."))
                }
            }
        }

        toggleButton.onClick {
            if (guestAccessOpen) {
                // Design review D16: revoking must not silently leave already-connected guests
                // inside the room -- the server disconnects them, but the moderator must be told
                // that BEFORE confirming, not be surprised by it afterwards (Norman: visible
                // system status).
                confirmDialog(
                    title = tr("Gastzugang beenden"),
                    message =
                        tr(
                            "Bereits verbundene Gäste, auch Freund-Konten, werden sofort aus der Besprechung entfernt. " +
                                "Neue Gäste können nicht mehr beitreten. Mitglieder Ihrer eigenen Organisation sind " +
                                "nicht betroffen.",
                        ),
                    confirmLabel = tr("Gastzugang beenden"),
                ) { applyGuestAccess(false) }
            } else {
                applyGuestAccess(true)
            }
        }

        inviteButton.onClick {
            // Security-audit fix: the organization name is not in scope at this call site by
            // default (unlike the guest pre-join lobby) -- fetch it via getGuestJoinInfo, the same
            // RPC that already exposes it to any ACTIVE member on this room (never the
            // BOARD/ADMIN/TREASURER-only OrganizationSettingsService), rather than substituting the
            // room's own title. On failure (or if the org name comes back blank), conferenceInviteText
            // simply drops the "bei {org}" clause -- never fabricates a wrong one.
            AppScope.launch {
                val info = guarded { rpcService<IConferenceService>().getGuestJoinInfo(room.id) }
                val inviteText = conferenceInviteText(window.location.origin, room.id, roomTitle, info?.organizationName)
                // D6: no precedent for `navigator.clipboard` anywhere in this client -- `writeText`
                // rejects in non-secure contexts and can be permission-blocked, so this is never a
                // silent no-op: on success a toast, on failure/absence a read-only, pre-selected text
                // field the moderator can still copy by hand.
                val clipboard: dynamic = window.navigator.asDynamic().clipboard
                if (clipboard == null || clipboard == undefined) {
                    showInviteTextFallback(callPanel, inviteText)
                } else {
                    val promise: dynamic = clipboard.writeText(inviteText)
                    promise.then(
                        { notifySuccess(tr("Einladung in die Zwischenablage kopiert.")) },
                        { showInviteTextFallback(callPanel, inviteText) },
                    )
                }
            }
        }
    }

    // V1.0 Videokonferenzen, Wave 9 "Stream-Pause bei geheimen Abstimmungen" -- its OWN, further
    // spatially separate control row, built UNCONDITIONALLY like [guestAccessRow] immediately above:
    // badge for everyone, buttons moderator-only. Ohne diese Bindung ist der gesamte Wave-9-Schutz
    // wirkungslos (`SecretBallotStreamLock`/`setRoomMeeting` KDoc) -- eine geheime Wahl kann den
    // Stream nur pausieren, wenn IRGENDJEMAND diesen Raum vorher an eine Sitzung gebunden hat, also
    // muss diese Zeile sichtbar bleiben, auch wenn (der Normalfall) nichts gebunden ist -- nie hinter
    // einem "erweiterte Einstellungen"-Toggle versteckt.
    // V1.2.10 -- Empfänger `moreSheet` statt `callPanel`, siehe guestAccessRow oben.
    val meetingBindingRow = setupHost.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap lapis-conference-config-row") }
    meetingBindingRow.div(tr("Sitzung:")) { addCssClasses("text-muted small") }
    var boundMeetingId = room.meetingId
    var boundMeetingTitle = room.meetingTitle
    val meetingBindingBadge = meetingBindingRow.statusBadge("", "secondary")
    // V1.9.25 -- a room without a Sitzung has no ballots; the moderator who can bind one is told so, calmly. `voteBoundFromServer` is what
    // the room-voting query last said (`null` until it answered; then the room's own knowledge decides).
    var voteBoundFromServer: Boolean? = null
    val voteBindingHint =
        if (canModerate) {
            meetingBindingRow.div(tr("Sitzung zuordnen, um Abstimmungen im Raum zu ermöglichen")) { addCssClasses("text-muted small") }
        } else {
            null
        }

    fun updateVoteBindingHint() {
        if (voteBoundFromServer ?: (boundMeetingId != null)) voteBindingHint?.hide() else voteBindingHint?.show()
    }
    updateVoteBindingHint()

    fun updateMeetingBindingUi() {
        meetingBindingBadge.content =
            boundMeetingTitle?.let { gettext("Sitzung: %1", it) } ?: tr("Sitzung: nicht zugeordnet")
        meetingBindingBadge.removeCssClass("text-bg-secondary")
        meetingBindingBadge.removeCssClass("text-bg-info")
        meetingBindingBadge.addCssClass(if (boundMeetingId != null) "text-bg-info" else "text-bg-secondary")
    }
    updateMeetingBindingUi()

    if (canModerate) {
        val assignMeetingButton = meetingBindingRow.button(tr("Sitzung zuordnen"), style = ButtonStyle.OUTLINEPRIMARY)
        assignMeetingButton.addCssClass("btn-sm")
        val unassignMeetingButton =
            meetingBindingRow.actionButton(
                ActionIcon.REMOVE,
                tr("Zuordnung aufheben"),
                style = ButtonStyle.OUTLINESECONDARY,
            )
        unassignMeetingButton.addCssClass("btn-sm")
        if (boundMeetingId == null) unassignMeetingButton.hide()

        fun applyMeetingBinding(meetingId: String?) {
            assignMeetingButton.disabled = true
            unassignMeetingButton.disabled = true
            AppScope.launch {
                // A ConflictException here (open secret ballot on either the currently bound or the
                // newly requested Sitzung, see [IConferenceService.setRoomMeeting] KDoc) surfaces
                // through guarded{}'s own generic toast -- no bespoke handling needed, same posture
                // [applyGuestAccess] above already takes for its own ConflictException path.
                val result = guarded { rpcService<IConferenceService>().setRoomMeeting(room.id, meetingId) }
                assignMeetingButton.disabled = false
                unassignMeetingButton.disabled = false
                // Rule: only update UI state once the guarded {} call's result confirms success --
                // never optimistically before the RPC resolves (same discipline [applyGuestAccess]
                // already follows).
                if (result != null) {
                    boundMeetingId = result.meetingId
                    boundMeetingTitle = result.meetingTitle
                    updateMeetingBindingUi()
                    // V1.9.25: the room's ballots follow the Sitzung -- ask again at once
                    voteBoundFromServer = null
                    updateVoteBindingHint()
                    voteController?.refreshNow()
                    meetingController?.refreshNow()
                    if (boundMeetingId == null) unassignMeetingButton.hide() else unassignMeetingButton.show()
                    notifySuccess(if (boundMeetingId != null) tr("Sitzung zugeordnet.") else tr("Zuordnung aufgehoben."))
                }
            }
        }

        // V1.9.242: the list of planned Sitzungen is fetched first; the button shows that it is working and ignores a second (queued) click
        var loadingMeetings = false
        assignMeetingButton.onClick {
            if (loadingMeetings) return@onClick
            loadingMeetings = true
            assignMeetingButton.showBusy(true, busyText = gettext("Sitzungen werden geladen …"), idleText = gettext("Sitzung zuordnen"))
            AppScope.launch {
                try {
                    val meetings = guarded { rpcService<IGovernanceService>().listMeetings(status = MeetingStatus.PLANNED) }
                    if (meetings.isNullOrEmpty()) {
                        notifyError(tr("Keine geplanten Sitzungen vorhanden."))
                        return@launch
                    }
                    assignMeetingDialog(meetings) { meetingId -> applyMeetingBinding(meetingId) }
                } finally {
                    loadingMeetings = false
                    assignMeetingButton.showBusy(false, busyText = "", idleText = gettext("Sitzung zuordnen"))
                }
            }
        }

        unassignMeetingButton.onClick { applyMeetingBinding(null) }
    }

    // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- its OWN, further spatially separate control
    // row, moderator-only. Design review verdict #1 (must-fix): this row must NOT share the
    // "Moderator:"/endButton row -- placing "Alle zurückholen" next to "Für alle beenden" would
    // violate this file's own repeated rule that near-identical destructive-looking actions must
    // never sit adjacent (Tesler). `canModerate` is always `false` inside a breakout call, so this
    // never renders there -- see that val's own KDoc "no breakout-room moderator".
    // Forward reference -- `refreshRoster` (the roster's breakout-reassignment select column reads
    // `currentBreakoutRooms`) is declared further below in this function, same "DOM position vs.
    // declaration order" split `showTitleEditMode` already establishes for `renderTitleViewMode`/
    // `renderTitleEditMode`. Assigned right after `refreshRoster` itself is declared; only ever
    // CALLED from click handlers below, which fire long after that assignment has happened.
    lateinit var refreshRosterRef: () -> Unit
    var breakoutCreateButton: Button? = null
    var breakoutRecallButton: Button? = null
    // V1.2.10 -- Empfänger `moreSheet` statt `callPanel`, siehe guestAccessRow oben.
    val breakoutOverviewPanel = moreSheet.vPanel(spacing = 2) { addCssClasses("ms-2 lapis-conference-config-row") }
    breakoutOverviewPanel.hide()
    // The moderator's own local mirror of the currently open batch -- kept in sync purely from the
    // RETURN VALUE of createBreakoutRooms/assignParticipants/recallAll (event-driven, no dedicated
    // "list open breakout rooms" RPC exists -- see IConferenceBreakoutService KDoc). Always in the
    // SAME order the server computes `breakoutIndex` against (createdAt ASC, id ASC -- see that
    // service's own KDoc "stable meaning across the two RPCs"), so this list's own index can be
    // reused verbatim as `breakoutIndex` when the roster's per-row reassignment select fires below.
    var currentBreakoutRooms: List<ConferenceBreakoutRoomDto> = emptyList()

    fun renderBreakoutOverview() {
        breakoutOverviewPanel.removeAll()
        if (currentBreakoutRooms.isEmpty()) {
            breakoutOverviewPanel.hide()
            return
        }
        breakoutOverviewPanel.show()
        currentBreakoutRooms.forEach { breakoutRoomDto ->
            val names = breakoutRoomDto.assignedDisplayNames.ifEmpty { listOf(gettext("niemand zugewiesen")) }
            // Security audit follow-up (untrusted-text sanitization gaps): breakoutRoomDto.label is host-assigned
            // free text (same category as target.label sanitized elsewhere in this file) and
            // assignedDisplayNames are member display names -- sanitize the whole composed result.
            breakoutOverviewPanel.div(sanitizeUntrustedI18nText(gettext("%1: %2", breakoutRoomDto.label, names.joinToString(", ")))) {
                addCssClasses("text-muted small")
            }
        }
    }

    fun updateBreakoutControlsVisibility() {
        if (currentBreakoutRooms.isNotEmpty()) {
            breakoutCreateButton?.hide()
            breakoutRecallButton?.show()
        } else {
            breakoutCreateButton?.show()
            breakoutRecallButton?.hide()
        }
        renderBreakoutOverview()
    }

    // V1.9.108 -- "Moderation" disclosure (mute on join, lock the microphones), next to the guest-access row. Only the moderation sees it;
    // the server re-checks every call. The room form of the lobby does not exist (D4), so the options live here, inside the running room.
    if (canModerate) {
        fun applyAudioPolicy(
            muteOnJoin: Boolean,
            mayUnmute: Boolean,
            revert: () -> Unit,
        ) {
            moderationPanel?.setBusy(true)
            AppScope.launch {
                val result = guarded { rpcService<IConferenceModerationService>().setRoomAudioPolicy(room.id, muteOnJoin, mayUnmute) }
                moderationPanel?.setBusy(false)
                if (result != null) {
                    roomMuteOnJoin = result.muteOnJoin
                    roomMayUnmute = result.participantsMayUnmute
                    moderationPanel?.setState(roomMuteOnJoin, roomMayUnmute)
                    refreshRosterRef()
                } else {
                    revert()
                    // The server stores the policy first and only then talks to LiveKit, so a failed call can still have changed the row.
                    // Never keep a local guess: re-read the room and show the stored state (otherwise the next switch would send a stale
                    // "may unmute" and silently lock or unlock the room).
                    val stored = guarded { rpcService<IConferenceService>().getRoom(room.id) }
                    val resynced =
                        conferenceAudioPolicyResync(
                            local = ConferenceAudioPolicyState(roomMuteOnJoin, roomMayUnmute),
                            stored = stored?.let { ConferenceAudioPolicyState(it.muteOnJoin, it.participantsMayUnmute) },
                        )
                    roomMuteOnJoin = resynced.muteOnJoin
                    roomMayUnmute = resynced.participantsMayUnmute
                    moderationPanel?.setState(roomMuteOnJoin, roomMayUnmute)
                }
            }
        }
        moderationPanel =
            ConferenceModerationPanel(
                parent = moreSheet,
                muteOnJoin = roomMuteOnJoin,
                participantsMayUnmute = roomMayUnmute,
                broadcastView = roomBroadcastView,
                onBroadcastView = { view, revert ->
                    moderationPanel?.setBusy(true)
                    AppScope.launch {
                        val result = guarded { rpcService<IConferenceModerationService>().setRoomBroadcastView(room.id, view) }
                        moderationPanel?.setBusy(false)
                        if (result != null) {
                            roomBroadcastView = result.broadcastView
                            moderationPanel?.setBroadcastView(roomBroadcastView)
                        } else {
                            revert()
                        }
                    }
                },
                joinLeaveSounds = roomJoinLeaveSounds,
                onJoinLeaveSounds = { enabled, revert ->
                    moderationPanel?.setBusy(true)
                    AppScope.launch {
                        val result = guarded { rpcService<IConferenceModerationService>().setRoomJoinLeaveSounds(room.id, enabled) }
                        moderationPanel?.setBusy(false)
                        if (result != null) {
                            roomJoinLeaveSounds = result.joinLeaveSounds
                            moderationPanel?.setJoinLeaveSounds(roomJoinLeaveSounds)
                            joinLeaveSwitchRow?.refresh()
                        } else {
                            revert()
                        }
                    }
                },
                onPause = { pauseToggleRef() },
                onGuestShare = if (joinToken.eventId != null) { identity, allow -> guestShareController?.act(identity, allow) } else null,
                onOpened = { guestShareController?.refreshNow() },
                reactions = roomReactionsEnabled,
                onReactions = { enabled, revert ->
                    moderationPanel?.setBusy(true)
                    AppScope.launch {
                        val result = guarded { rpcService<IConferenceModerationService>().setRoomReactions(room.id, enabled) }
                        moderationPanel?.setBusy(false)
                        if (result != null) {
                            roomReactionsEnabled = result.reactionsEnabled
                            moderationPanel?.setReactions(roomReactionsEnabled)
                            reactionsEnabledSink(roomReactionsEnabled)
                        } else {
                            revert()
                        }
                    }
                },
                onMuteOnJoin = { value, revert -> applyAudioPolicy(muteOnJoin = value, mayUnmute = roomMayUnmute, revert = revert) },
                onLock = { locked, revert ->
                    if (locked) {
                        // The switch is put back at once; it only moves when the server has confirmed the lock (after the question).
                        revert()
                        AppScope.launch {
                            val openMicrophones =
                                guarded { rpcService<IConferenceModerationService>().estimateMuteAll(room.id) } ?: return@launch
                            conferenceLockDialog(openMicrophones) {
                                applyAudioPolicy(muteOnJoin = roomMuteOnJoin, mayUnmute = false, revert = {})
                            }
                        }
                    } else {
                        applyAudioPolicy(muteOnJoin = roomMuteOnJoin, mayUnmute = true, revert = revert)
                    }
                },
            )
        // V1.9.282 -- the "Gäste" section (event rooms only): who may share, read from the server; the roster supplies who is there
        moderationPanel?.guestShare?.let { section ->
            val controller =
                GuestShareController(
                    scope = AppScope,
                    section = section,
                    loadState = { guarded { rpcService<IConferenceModerationService>().guestScreenShareState(room.id) } },
                    setShare = { identity, allow ->
                        guarded { rpcService<IConferenceModerationService>().setGuestScreenShare(room.id, identity, allow) }?.outcome
                    },
                    guests =
                        {
                            tiles.values
                                .filter { it.identity.startsWith(GUEST_SHARE_IDENTITY_PREFIX) }
                                .sortedBy { it.displayName }
                                .map { GuestShareGuest(identity = it.identity, displayName = it.displayName) }
                        },
                    sharingIdentities = {
                        activeScreenShare
                            ?.first
                            ?.takeIf {
                                it.startsWith(
                                    GUEST_SHARE_IDENTITY_PREFIX,
                                )
                            }?.let { setOf(it) }
                            .orEmpty()
                    },
                    recordingActive = { activeRecordingDto != null },
                    streamActive = { activeStreamDto != null },
                    notify = { line ->
                        notices.announce(line.text, assertive = line.error)
                        if (line.error) notifyError(line.text) else notifySuccess(line.text)
                    },
                    failed = {},
                )
            guestShareController = controller
            guestShareChanged = { controller.onRoomChanged() }
            controller.render()
        }
    }

    if (canModerate) {
        // V1.2.10 -- Empfänger `moreSheet` statt `callPanel`, siehe guestAccessRow oben.
        val breakoutRow = moreSheet.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap lapis-conference-config-row") }
        breakoutRow.div(tr("Breakout-Räume:")) { addCssClasses("text-muted small") }
        val createBtn = breakoutRow.button(tr("Räume erstellen und verteilen"), style = ButtonStyle.OUTLINEPRIMARY)
        breakoutCreateButton = createBtn
        val recallBtn = breakoutRow.button(tr("Alle zurückholen"), style = ButtonStyle.WARNING)
        recallBtn.hide()
        breakoutRecallButton = recallBtn
        updateBreakoutControlsVisibility()

        createBtn.onClick {
            // Design review, locked copy -- shown ONLY if a recording/stream is currently active on
            // the main room at the moment the dialog opens; omitted otherwise (D11/D14 "invisible
            // when not relevant" posture).
            breakoutCreateDialog(mediaActive = activeRecordingDto != null || activeStreamDto != null) { roomCount ->
                createBtn.disabled = true
                AppScope.launch {
                    val result =
                        guarded {
                            rpcService<IConferenceBreakoutService>().createBreakoutRooms(
                                room.id,
                                ConferenceBreakoutPlanInput(roomCount = roomCount),
                            )
                        }
                    createBtn.disabled = false
                    if (result != null) {
                        currentBreakoutRooms = result
                        updateBreakoutControlsVisibility()
                        refreshRosterRef()
                        notifySuccess(gettext("%1 Breakout-Räume erstellt und Teilnehmende verteilt.", roomCount))
                    }
                }
            }
        }

        recallBtn.onClick {
            breakoutRecallConfirmDialog {
                recallBtn.disabled = true
                AppScope.launch {
                    val count = guarded { rpcService<IConferenceBreakoutService>().recallAll(room.id) }
                    recallBtn.disabled = false
                    if (count != null) {
                        currentBreakoutRooms = emptyList()
                        updateBreakoutControlsVisibility()
                        refreshRosterRef()
                        notifySuccess(tr("Alle Teilnehmenden wurden in den Hauptraum zurückgeholt."))
                    }
                }
            }
        }
    }

    // D8/D3: a combined container for 0-2 badge rows (recording/streaming render as DISTINCT rows,
    // never merged), so the fix for finding 7 (LiveKit's active_recording flag is true for a
    // streaming-only egress too) has somewhere honest to render -- see [conferenceStatusBadgeRows].
    val statusBadgesPanel = callPanel.vPanel(spacing = 4) { addCssClass("lapis-conference-status-badges") }
    statusBadgesPanel.hide()
    val recordingDetailLine = callPanel.div { addCssClasses("text-muted small lapis-conference-detail-line") }
    recordingDetailLine.hide()
    val streamDetailLine = callPanel.div { addCssClasses("text-muted small lapis-conference-detail-line") }
    streamDetailLine.hide()
    // D7: one row per destination, honest interim/terminal states -- see [updateStreamTargetsPanel].
    // V1.9.275: retry state, reason and "Neu verbinden" per target -- see [StreamTargetsPanel]. The refresh hook is assigned further down,
    // once the functions it calls exist (local functions cannot be referenced before their declaration).
    var afterStreamReconnect: () -> Unit = {}
    val streamTargetsPanel =
        StreamTargetsPanel(
            onReconnect = { destinationId, key ->
                val stream = activeStreamDto
                if (stream == null) {
                    null
                } else {
                    val result = guarded { rpcService<IConferenceStreamingService>().reconnectStreamTarget(stream.id, destinationId, key) }
                    if (result != null) {
                        activeStreamDto = result
                        afterStreamReconnect()
                    }
                    result
                }
            },
        ).also { callPanel.add(it) }
    // V1.9.274: "Kommentare öffnen" per target -- moderators only, kept apart from [streamTargetsPanel] (which is hidden while PAUSED).
    val streamCommentsPanel = StreamCommentsPanel().also { callPanel.add(it) }

    // D3/D4: non-blocking, dual-action, no auto-fade, no silent timeout -- see file KDoc.
    // V1.2.10 -- `lapis-conference-transparency-banner`: sticky beim Scrollen (theme.css), damit die
    // DSGVO-Transparenz-Meldung auf schmalen Viewports nicht aus dem sichtbaren Bereich läuft.
    val recordingBanner =
        callPanel.vPanel(spacing = 6) { addCssClasses("border border-danger rounded p-2 lapis-conference-transparency-banner") }
    recordingBanner.hide()
    // D16: a screen-reader user must be told with the same immediacy a sighted user sees the banner.
    recordingBanner.addAfterInsertHook { vnode -> (vnode.elm as? HTMLElement)?.setAttribute("role", "alert") }
    val recordingBannerText = recordingBanner.div(CONFERENCE_RECORDING_BANNER_TEXT) { addCssClass("fw-bold") }
    val recordingBannerButtons = recordingBanner.hPanel(spacing = 8) { addCssClasses("flex-wrap") }
    val recordingBannerAckButton = recordingBannerButtons.button(tr("Verstanden"), style = ButtonStyle.PRIMARY)
    val recordingBannerLeaveButton =
        recordingBannerButtons.button(tr("Besprechung verlassen"), style = ButtonStyle.OUTLINESECONDARY)
    recordingBannerAckButton.onClick {
        recordingBannerAcknowledged = true
        recordingBanner.hide()
    }
    // Delegates to the REAL leave button's own DOM element rather than duplicating the leave flow
    // (which lives on `session`, declared further down this function) -- see block comment above.
    recordingBannerLeaveButton.onClick { leaveButton.getElement()?.click() }

    // Wave 3 -- same shape/discipline as the recording banner above, own text/own acknowledge state
    // (D3: the two facts -- "is being recorded" / "is being streamed" -- must stay independently
    // dismissable, never coupled).
    // V1.2.10 -- same sticky treatment as recordingBanner immediately above.
    val streamBanner =
        callPanel.vPanel(spacing = 6) { addCssClasses("border border-danger rounded p-2 lapis-conference-transparency-banner") }
    streamBanner.hide()
    streamBanner.addAfterInsertHook { vnode -> (vnode.elm as? HTMLElement)?.setAttribute("role", "alert") }
    streamBanner.div(CONFERENCE_STREAM_BANNER_TEXT) { addCssClass("fw-bold") }
    val streamBannerButtons = streamBanner.hPanel(spacing = 8) { addCssClasses("flex-wrap") }
    val streamBannerAckButton = streamBannerButtons.button(tr("Verstanden"), style = ButtonStyle.PRIMARY)
    val streamBannerLeaveButton = streamBannerButtons.button(tr("Besprechung verlassen"), style = ButtonStyle.OUTLINESECONDARY)
    streamBannerAckButton.onClick {
        streamBannerAcknowledged = true
        streamBanner.hide()
    }
    streamBannerLeaveButton.onClick { leaveButton.getElement()?.click() }

    // V1.0 Videokonferenzen, Wave 9 "Stream-Pause bei geheimen Abstimmungen" -- a separate,
    // undismissable banner, deliberately NOT built like [streamBanner] (no "Verstanden"/"Besprechung
    // verlassen" buttons, no acknowledged-flag): this pause is temporary and server-driven, not a
    // one-time notice a participant clicks away -- the banner must reappear on every future secret
    // ballot without ever needing to be "re-armed", and there is nothing for a participant to
    // meaningfully act on besides waiting. `warning` (not `danger`) matches
    // [conferenceStreamStatusColor]'s own PAUSING/PAUSED-adjacent hue, not an alarm.
    //
    // V1.9.26: the same banner now speaks for the whole secret ballot ("Geheime Wahl läuft: ..." -- see [secretBallotBannerText]); it is a
    // polite status (a changed text must not be re-announced as an alarm), has still no close button, and stays in the call surface so a
    // guest sees it too.
    //
    // V1.9.254: it is also THE banner of the pause mode ("⏸ Pause: ..."): one room notice, never a second bar (`lapis-room-notice`). The
    // "Fortsetzen" button in it is built once and shown to moderators only.
    val secretBallotPauseBanner = callPanel.vPanel(spacing = 6) { addCssClasses("border border-warning rounded p-2 lapis-room-notice") }
    secretBallotPauseBanner.hide()
    secretBallotPauseBanner.setAttribute("role", "status")
    secretBallotPauseBanner.setAttribute("aria-live", "polite")
    val secretBallotBannerLine = secretBallotPauseBanner.div("") { addCssClass("fw-bold") }
    // V1.9.255 -- second line while the room pause holds the stream: whether the pause picture is sent (see roomPauseFeedLine)
    val pauseFeedBannerLine = secretBallotPauseBanner.div("") { addCssClass("small") }
    pauseFeedBannerLine.hide()
    var shownPauseFeedLine: String? = null
    // the "Fortsetzen" button is a sibling directly under the banner (created after updateSecretBallotBanner): the ballot banner itself has no button
    var bannerResumeButton: io.kvision.html.Button? = null
    var pauseBusy: PauseBusy? = null
    var refreshCaptureStateRef: suspend () -> Unit = {}

    fun refreshPauseControls(roomPause: RoomPauseScope?) {
        val state = pauseButtonStateOf(roomPause, activeRecordingDto, activeStreamDto, pauseBusy)
        moderationPanel?.setPause(state)
        bannerResumeButton?.let { resume ->
            if (canModerate && roomPause != null) resume.show() else resume.hide()
            resume.disabled = pauseBusy != null
        }
    }

    pauseToggleRef = toggle@{
        if (!canModerate || pauseBusy != null) return@toggle
        val resuming = clientRoomPauseScope(activeRecordingDto, activeStreamDto) != null
        val state = pauseButtonStateOf(clientRoomPauseScope(activeRecordingDto, activeStreamDto), activeRecordingDto, activeStreamDto, null)
        // an unavailable option swallows the click (the reason is on the button); no request
        if (!resuming && !state.available) return@toggle
        pauseBusy = if (resuming) PauseBusy.RESUMING else PauseBusy.PAUSING
        refreshPauseControls(clientRoomPauseScope(activeRecordingDto, activeStreamDto))
        AppScope.launch {
            guarded {
                val service = rpcService<IConferenceModerationService>()
                if (resuming) service.resumeRoomCapture(room.id) else service.pauseRoomCapture(room.id)
            }
            pauseBusy = null
            // the state comes from the server DTOs, never from a local guess
            refreshCaptureStateRef()
            refreshPauseControls(clientRoomPauseScope(activeRecordingDto, activeStreamDto))
        }
    }
    var recordingStateKnown = false
    var shownBannerText: String? = null

    // The panel hears the stream status through this sink (assigned once the panel exists; `updateStreamButtonsVisibility` is declared earlier).
    var streamStateSink: (ConferenceStreamStatus?, ConferenceStreamPauseReason?) -> Unit = { _, _ -> }

    fun secretBallotOpen(): Boolean = voteController?.state?.ballots?.any { it.isSecretBallotRunning() } == true

    fun updateSecretBallotBanner() {
        val votes = voteController?.state
        val secretOpen: Boolean? =
            if (votes == null ||
                votes.bound == null
            ) {
                null
            } else {
                votes.bound == true && votes.ballots.any { it.isSecretBallotRunning() }
            }
        val recordingActive =
            when {
                activeRecordingDto != null -> true
                recordingStateKnown -> false
                else -> null
            }
        val roomPause = clientRoomPauseScope(activeRecordingDto, activeStreamDto)
        val text =
            secretBallotBannerText(
                secretOpen,
                StreamMirrorState(activeStreamDto?.status, activeStreamDto?.pauseReason),
                recordingActive,
                roomPause,
            )
        refreshPauseControls(roomPause)
        val feedLine = if (roomPause != null) roomPauseFeedLine(activeStreamDto) else null
        if (feedLine != shownPauseFeedLine) {
            shownPauseFeedLine = feedLine
            if (feedLine == null) {
                pauseFeedBannerLine.hide()
            } else {
                pauseFeedBannerLine.content = feedLine
                pauseFeedBannerLine.show()
            }
        }
        if (text == shownBannerText) return
        shownBannerText = text
        if (text == null) {
            secretBallotPauseBanner.hide()
        } else {
            secretBallotBannerLine.content = text
            secretBallotPauseBanner.show()
        }
    }

    bannerResumeButton =
        callPanel.button(tr("▶ Fortsetzen"), style = ButtonStyle.OUTLINESECONDARY).also {
            it.hide()
            it.onClick { pauseToggleRef() }
        }

    // V1.9.70 -- the snapshot the dock's mini bar shows (no personal data, no title). Published at every place that changes one of its
    // inputs: `transition`, the mic/camera state functions, the screen-share click, `updateStatusBadgesAndTitle` and the vote callback.
    // V1.9.127 -- what the mini bar says about the raised hands (set by `refreshHandUi`, declared here because the snapshot is built earlier).
    var dockHandRaisedSelf = false
    var dockRaisedHandsCount: Int? = null
    // V1.9.133 -- the conference timer for the mini bar / floating window (digits and phase only; set by `refreshTimerUi`).
    var dockTimer: DockTimer? = null

    fun dockSnapshot(): DockSnapshot =
        DockSnapshot(
            micOn = micEnabled,
            cameraOn = cameraEnabled,
            screenSharing = screenShareEnabled,
            recording = activeRecordingDto != null,
            streaming = activeStreamDto != null,
            // V1.9.254: the room pause has its own badge (roomPause) -- streamPaused is only the secret ballot / a moderator's pause
            streamPaused =
                activeStreamDto?.status.let { it == ConferenceStreamStatus.PAUSED || it == ConferenceStreamStatus.PAUSING } &&
                    !activeStreamDto.pausedByRoom(),
            roomPause = clientRoomPauseScope(activeRecordingDto, activeStreamDto),
            voteOpen = (voteController?.state?.badgeCount() ?: 0) > 0,
            handRaisedSelf = dockHandRaisedSelf,
            raisedHandsCount = dockRaisedHandsCount,
            timer = dockTimer,
            transitioning =
                when (connectionState) {
                    is ConferenceConnectionState.Connecting, is ConferenceConnectionState.Reconnecting -> DockTransition.CONNECTING
                    is ConferenceConnectionState.Resolving -> DockTransition.BREAKOUT_SWITCH
                    else -> null
                },
        )

    fun publishDock() {
        // a call that was ended hard or replaced no longer speaks for the dock
        if (!ConferenceDock.isCurrent(dockGeneration) || !ConferenceDock.isCurrentInstance(dockInstance)) return
        ConferenceDock.publish(dockSnapshot())
    }

    // D8: the ONE place either badge row or the document.title prefix is ever rendered -- always
    // from `activeRecordingDto`/`activeStreamDto` (server state), never from a raw LiveKit push
    // boolean. Declared first so every updater below can end by calling it.
    fun updateStatusBadgesAndTitle() {
        statusBadgesPanel.removeAll()
        val rows = conferenceStatusBadgeRows(activeRecordingDto, activeStreamDto)
        if (rows.isEmpty()) {
            statusBadgesPanel.hide()
        } else {
            statusBadgesPanel.show()
            rows.forEach { row -> statusBadgesPanel.statusBadge(row.text, row.color) }
        }
        // V1.9.70: the tab title belongs to the route that is shown; the undocked call only contributes the "● " marker
        // (PageTitle.apply asks the dock for it), it never writes a title of its own
        if (ConferenceDock.isAttached) {
            document.title = conferenceMediaDocumentTitle(baseDocumentTitle, activeRecordingDto != null, activeStreamDto != null)
        }
        publishDock()
    }

    // Wave 4, D1 -- inline rename in the in-call header, moderator-only. Placed HERE (not right next
    // to [titleRow]'s own creation above) because [submitRename] needs [updateStatusBadgesAndTitle]
    // already declared, so a successful rename can refresh the "● "-prefixed background-tab title
    // immediately -- see file KDoc "D1" and [baseDocumentTitle]'s own `var` comment. No modal:
    // renaming is trivially reversible, unlike every other `Modal(...)` in this file.
    //
    // `renderTitleViewMode`/`renderTitleEditMode` call each other (mutual recursion), which plain
    // sequential local `fun` declarations cannot express in either order -- one direction always
    // forward-references the other. `showTitleEditMode` is the indirection that breaks the cycle:
    // assigned once, right after `renderTitleEditMode` is declared, below.
    lateinit var showTitleEditMode: () -> Unit

    // V1.9.108: true while the rename field is up -- entering full screen then returns to the view state first (the field would be
    // hidden together with its focus otherwise, see `applyPanelVisibility`).
    var titleEditing = false

    fun renderTitleViewMode() {
        titleEditing = false
        titleRow.renderConferenceTitleView(roomTitle = roomTitle, canModerate = canModerate && setupRows, onEdit = { showTitleEditMode() })
    }

    fun renderTitleEditMode() {
        titleEditing = true
        titleRow.removeAll()
        // `submitRename` needs `editInput`/`saveButton`, which do not exist yet when the input's Enter hook is
        // wired -- hence the indirection (the hook must be registered BEFORE the input is added, see
        // [titleEditInput]).
        var submit: () -> Unit = {}
        val editInput = titleRow.titleEditInput(roomTitle) { submit() }
        val saveButton = titleRow.actionButton(ActionIcon.SAVE, tr("Speichern"), style = ButtonStyle.PRIMARY)
        val cancelButton = titleRow.actionButton(ActionIcon.CANCEL, tr("Abbrechen"), style = ButtonStyle.SECONDARY)
        cancelButton.onClick { renderTitleViewMode() }

        fun submitRename() {
            val newTitle = editInput.value.orEmpty().trim()
            if (newTitle.isBlank() || newTitle.length > MAX_ROOM_TITLE_LENGTH_CLIENT) {
                notifyError(gettext("Titel darf nicht leer sein und höchstens %1 Zeichen haben.", MAX_ROOM_TITLE_LENGTH_CLIENT))
                return
            }
            saveButton.disabled = true
            AppScope.launch {
                val result = guarded { rpcService<IConferenceService>().renameRoom(room.id, newTitle) }
                saveButton.disabled = false
                // Rule: only update UI state once the guarded {} call's result confirms success --
                // never optimistically before the RPC resolves.
                if (result != null) {
                    // Security audit follow-up (untrusted-text sanitization gaps): result.title echoes back the
                    // just-submitted (still untrusted) title -- sanitize before it reaches titleRow.h2(roomTitle).
                    roomTitle = sanitizeUntrustedI18nText(result.title)
                    baseDocumentTitle = roomTitle
                    updateStatusBadgesAndTitle()
                    renderTitleViewMode()
                }
            }
        }
        submit = ::submitRename
        saveButton.onClick { submitRename() }
    }
    showTitleEditMode = ::renderTitleEditMode
    renderTitleViewMode()

    fun updateRecordingDetailLine() {
        val active = activeRecordingDto
        if (active != null) {
            recordingDetailLine.content =
                conferenceRecordingStartedLabel(active.startedByDisplayName, active.startedAt) + " · " +
                gettext("Ansicht: %1.", conferenceRecordingLayoutLabel(active.layout))
            recordingBannerText.content = conferenceRecordingBannerText(active.layout)
            recordingDetailLine.show()
        } else {
            recordingDetailLine.hide()
        }
        updateStatusBadgesAndTitle()
    }

    /**
     * Live-verification fix (2026-08-09, Wave 3 verification step) -- while [activeStreamDto] is
     * [ConferenceStreamStatus.PAUSED], the per-target `PENDING`/`ACTIVE`/`FINISHED`/`FAILED` chips
     * are hidden rather than rendered from [ConferenceStreamDto.targets]' last-known values. Found
     * live: [StreamPoller][network.lapis.cloud.server.conference.StreamPoller]'s own `handlePaused`
     * deliberately does NOT touch `conference_stream_target` rows while paused (there is no egress
     * left to poll, see that method's own KDoc) -- so every target row keeps reporting whatever
     * status it had the instant BEFORE `pauseStream` stopped the egress (typically `ACTIVE`, i.e.
     * "Live"). Rendering that stale value verbatim produced a real, reproducible bug: pausing a
     * genuinely live two-destination stream against the real Colima stack left both per-destination
     * chips reading "Live" indefinitely, even though `rtmp-sink`'s own logs showed a real RTMP EOF
     * on both connections. The honest fix is the same "we don't know right now" discipline D7 already
     * established for the `PENDING` interim state -- while paused there genuinely is no live
     * per-target signal to show, so none is shown; the top badge's "ist unterbrochen" (see
     * [conferenceStreamBadgeVerbPhrase]) and the moderator's "Stream fortsetzen" button already
     * communicate the state without a stale, contradicting "Live" chip underneath.
     */
    fun updateStreamTargetsPanel() {
        streamTargetsPanel.update(activeStreamDto, canManage = moderation != null)
    }

    // V1.9.274 -- "Kommentare öffnen" and the viewer address editor, see [StreamCommentsPanel].
    fun updateStreamCommentsPanel() {
        streamCommentsPanel.update(
            stream = activeStreamDto,
            canModerate = moderation != null,
            onTargetSaved = { updated ->
                activeStreamDto =
                    activeStreamDto?.let { current ->
                        current.copy(targets = current.targets.map { if (it.destinationId == updated.destinationId) updated else it })
                    }
            },
        )
    }

    fun updateStreamDetailLine() {
        val active = activeStreamDto
        if (active != null) {
            streamDetailLine.content = conferenceStreamStartedLabel(active.startedByDisplayName, active.startedAt, active.layout)
            streamDetailLine.show()
        } else {
            streamDetailLine.hide()
        }
        updateStreamTargetsPanel()
        updateStreamCommentsPanel()
        updateStatusBadgesAndTitle()
    }

    fun updateRecordButtonLabel() {
        val group = moderation ?: return
        // PROCESSING can reach this control through `pollInFlightRecordingStatus`: not recording any more, not clickable (the view
        // disables it). Idle (nothing / READY / FAILED) is the start state.
        val view =
            recordingToggleView(
                activeRecordingDto?.status,
                recordingCanStart(
                    canModerate = canModerate,
                    recordingAvailable = recordingAvailable,
                    activeRecording = activeRecordingDto,
                    captureBlocked = captureBlockedReason() != null,
                ),
                blockedReason = captureBlockedReason(),
            )
        group.applyRecording(view)
        recordTwin?.text = view.title
        mirrorUnavailable(recordTwin, view)
        updateActionStatusLine()
    }

    // Wave 3, D6: resume shows a real "in flight" transitional state (button-disabled while the
    // NEW egress connects, see [onStreamResumeClicked]) rather than jumping straight back to
    // steady-state "Live-Stream läuft" -- so this function only ever governs which of the four
    // buttons is VISIBLE per [ConferenceStreamStatus], never their disabled-while-in-flight state
    // (each click handler owns that directly around its own `guarded {}` call, rule 2).
    //
    // V1.0 Wave 9 "Stream-Pause bei geheimen Abstimmungen" -- this is also the ONE function that
    // drives [secretBallotPauseBanner]'s visibility, folded in here (rather than duplicated at every
    // `activeStreamDto = ...` call site the way [streamBanner]'s own show()/hide() calls are) because
    // every one of those sites already calls this function right after mutating `activeStreamDto` --
    // routing the banner through the SAME single choke point makes it structurally impossible to
    // forget a transition, at the cost of the banner not being a one-time "just happened" notice like
    // [streamBanner] (it is not one -- see [secretBallotPauseBanner]'s own declaration comment). This
    // update happens BEFORE the buttons' own null-guard below so it still runs for a PLAIN
    // PARTICIPANT, for whom `moderation` is `null` (`canModerate == false`) --
    // the pause is everyone's business, not the moderator's alone (design review D7 "everyone in the
    // room has a legal right to know", same posture [IConferenceStreamingService.getActiveStream]
    // KDoc already establishes).
    fun updateStreamButtonsVisibility() {
        streamStateSink(activeStreamDto?.status, activeStreamDto?.pauseReason)
        updateSecretBallotBanner()
        val status = activeStreamDto?.status
        val pausedForSecretBallot =
            status == ConferenceStreamStatus.PAUSED && activeStreamDto?.pauseReason == ConferenceStreamPauseReason.SECRET_BALLOT

        // V1.9.66: start and stop are ONE toggle of the bar. A new stream while a secret ballot is open is already server-rejected
        // (`ConferenceStreamingService.startStream`'s `hasOpenSecretBallot` guard) -- the toggle is hidden then (see
        // `streamToggleView`), so it never invites a click the server will refuse.
        val view =
            streamToggleView(
                status,
                activeStreamDto?.pauseReason,
                conferenceStreamCanStart(canModerate, streamingAvailable, activeStreamDto, captureBlocked = captureBlockedReason() != null),
                blockedReason = captureBlockedReason(),
            )
        moderation?.applyStream(view)
        streamTwin?.text = view.title
        mirrorUnavailable(streamTwin, view)

        val pauseBtn = streamPauseButton
        val resumeBtn = streamResumeButton
        if (pauseBtn != null && resumeBtn != null) {
            // Pause only exists while LIVE (the fail-closed transitional states STARTING/PAUSING/STOPPING offer nothing to click).
            val showPause = status == ConferenceStreamStatus.LIVE
            // V1.0 Wave 9, D3 -- "hart verdrahtet, nicht über die UI deaktivierbar" (Konzeptnotiz): the resume control does not exist at
            // all while the pause reason is SECRET_BALLOT, never merely disabled. `resumeStream` rejects this server-side too
            // (`SecretBallotStreamLock.hasOpenSecretBallot`) -- this is the client-side mirror of that same fail-closed rule.
            val showResume = status == ConferenceStreamStatus.PAUSED && !pausedForSecretBallot
            if (showPause) pauseBtn.show() else pauseBtn.hide()
            if (showResume) resumeBtn.show() else resumeBtn.hide()
            if (streamingAvailable && (showPause || showResume)) streamSheetSection.show() else streamSheetSection.hide()
        }
        updateActionStatusLine()
    }

    // V1.9.275: now that both functions exist, the reconnect hook of [streamTargetsPanel] can refresh the screen.
    afterStreamReconnect = {
        updateStreamDetailLine()
        updateStreamButtonsVisibility()
    }

    fun onRecordButtonClicked() {
        val group = moderation ?: return
        val active = activeRecordingDto
        if (active == null) {
            // V1.9.158: an unavailable option swallows the click (the reason is shown on the line under the bar), no dialog, no request
            if (!recordingCanStart(
                    canModerate = canModerate,
                    recordingAvailable = recordingAvailable,
                    activeRecording = active,
                    captureBlocked = captureBlockedReason() != null,
                )
            ) {
                return
            }
            val participantOptions =
                untrustedOptions(
                    tiles.values.map { entry ->
                        entry.identity to (if (entry.isLocal) gettext("%1 (Sie)", entry.displayName) else entry.displayName)
                    },
                )
            startRecordingConfirmDialog(
                eventCapture = eventCapture,
                participantOptions = participantOptions,
                // pre-selected from the room's setting (RASTER = grid, SPEAKER = speaker); the dialog can still choose any layout
                defaultLayout = roomBroadcastView.toRecordingLayout(),
                selfIdentity = tiles.values.firstOrNull { it.isLocal }?.identity,
            ) { accessLevel, layout, chosenIdentity ->
                group.setRecordingBusy(true)
                AppScope.launch {
                    val result =
                        guarded {
                            try {
                                rpcService<IConferenceRecordingService>().startRecordingWithLayout(
                                    room.id,
                                    accessLevel,
                                    layout,
                                    chosenIdentity,
                                )
                            } catch (e: ConferenceRecordingAlreadyActiveException) {
                                // a second moderator was faster: say so, then show the recording that runs
                                notifyError(tr("Es läuft bereits eine Aufzeichnung."))
                                refreshRecordingStateRef()
                                null
                            } catch (e: EventRoomCaptureBlockedByAdminException) {
                                eventCapture = ConferenceEventCaptureState.EVENT_ROOM_CAPTURE_BLOCKED_BY_ADMIN
                                notifyError(captureBlockedReason().orEmpty())
                                updateRecordButtonLabel()
                                updateStreamButtonsVisibility()
                                null
                            } catch (e: EventRoomCaptureBlockedByOrganizerException) {
                                eventCapture = ConferenceEventCaptureState.EVENT_ROOM_CAPTURE_BLOCKED_BY_ORGANIZER
                                notifyError(captureBlockedReason().orEmpty())
                                updateRecordButtonLabel()
                                updateStreamButtonsVisibility()
                                null
                            } catch (e: EventRoomCaptureConsentMissingException) {
                                // V1.9.280: somebody entered (or was never counted) without the consent: the server did not start anything.
                                notifyError(typedRefusalText(e).orEmpty())
                                null
                            }
                        }
                    group.setRecordingBusy(false)
                    // Rule: only update UI state once the guarded {} call's result confirms success --
                    // never optimistically before the RPC resolves.
                    if (result != null) {
                        activeRecordingDto = result
                        notifySuccess(tr("Aufzeichnung gestartet."))
                        updateRecordingDetailLine()
                        updateRecordButtonLabel()
                    }
                }
            }
        } else if (active.status == ConferenceRecordingStatus.RECORDING) {
            stopRecordingConfirmDialog {
                group.setRecordingBusy(true)
                AppScope.launch {
                    val result = guarded { rpcService<IConferenceRecordingService>().stopRecording(active.id) }
                    group.setRecordingBusy(false)
                    if (result != null) {
                        activeRecordingDto = result
                        notifySuccess(tr("Aufzeichnung wird beendet."))
                        updateRecordingDetailLine()
                        updateRecordButtonLabel()
                    }
                }
            }
        }
    }

    // Wave 3: opens [startStreamDialog] -- the destination checklist doubles as the confirm surface
    // itself (D2, no re-typing). `listStreamTargets` is only ever called from here, after
    // `streamingAvailable`/`canModerate` are already known true (the button is disabled/hidden
    // otherwise, see [updateStreamButtonsVisibility]/[conferenceStreamCanStart]).
    fun onStreamStartClicked() {
        if (!conferenceStreamCanStart(
                canModerate,
                streamingAvailable,
                activeStreamDto,
                captureBlocked = captureBlockedReason() != null,
            )
        ) {
            return
        }
        val group = moderation ?: return
        group.setStreamBusy(true)
        AppScope.launch {
            val targets = guarded { rpcService<IConferenceStreamingService>().listStreamTargets() }
            group.setStreamBusy(false)
            if (targets.isNullOrEmpty()) {
                notifyError(
                    tr(
                        "Keine freigegebenen Stream-Ziele vorhanden -- bitte eine Administratorin oder " +
                            "einen Administrator kontaktieren.",
                    ),
                )
                return@launch
            }
            val participantOptions =
                untrustedOptions(
                    tiles.values.map { entry ->
                        entry.identity to (if (entry.isLocal) gettext("%1 (Sie)", entry.displayName) else entry.displayName)
                    },
                )
            startStreamDialog(
                targets,
                streamMaxDestinations,
                participantOptions,
                // pre-selected from the room's setting (RASTER = gallery, SPEAKER = speaker); the dialog can still choose any layout
                defaultLayout = conferenceStreamLayoutOf(roomBroadcastView),
            ) { destinationIds, layout, latencyMode, participantIdentity, inputs ->
                group.setStreamBusy(true)
                AppScope.launch {
                    val result =
                        guarded {
                            try {
                                // The typed keys live only in `inputs` of this call; nothing stores them.
                                rpcService<IConferenceStreamingService>().startStream(
                                    room.id,
                                    destinationIds,
                                    layout,
                                    latencyMode,
                                    participantIdentity,
                                    inputs,
                                )
                            } catch (e: ConferenceStreamBroadcastKeyMissingException) {
                                val label = targets.firstOrNull { it.id == e.destinationId }?.label.orEmpty()
                                notifyError(
                                    sanitizeUntrustedI18nText(gettext("Für ‚%1‘ fehlt der Stream-Schlüssel dieser Sendung.", label)),
                                )
                                null
                            } catch (e: ConferenceStreamViewerUrlRejectedException) {
                                val label = targets.firstOrNull { it.id == e.destinationId }?.label.orEmpty()
                                notifyError(
                                    sanitizeUntrustedI18nText(
                                        gettext("Diese Adresse passt nicht zu %1. Bitte die Adresse der Live-Sendung einfügen.", label),
                                    ),
                                )
                                null
                            } catch (e: EventRoomCaptureBlockedByAdminException) {
                                eventCapture = ConferenceEventCaptureState.EVENT_ROOM_CAPTURE_BLOCKED_BY_ADMIN
                                notifyError(captureBlockedReason().orEmpty())
                                updateRecordButtonLabel()
                                updateStreamButtonsVisibility()
                                null
                            } catch (e: EventRoomCaptureBlockedByOrganizerException) {
                                eventCapture = ConferenceEventCaptureState.EVENT_ROOM_CAPTURE_BLOCKED_BY_ORGANIZER
                                notifyError(captureBlockedReason().orEmpty())
                                updateRecordButtonLabel()
                                updateStreamButtonsVisibility()
                                null
                            } catch (e: EventRoomCaptureConsentMissingException) {
                                // V1.9.280: somebody entered (or was never counted) without the consent: the server did not start anything.
                                notifyError(typedRefusalText(e).orEmpty())
                                null
                            }
                        }
                    group.setStreamBusy(false)
                    // Rule: only update UI state once the guarded {} call's result confirms success --
                    // never optimistically before the RPC resolves.
                    if (result != null) {
                        val wasStreaming = activeStreamDto != null
                        activeStreamDto = result
                        updateStreamDetailLine()
                        updateStreamButtonsVisibility()
                        // The actor's own action is a deterministic "streaming just started" signal --
                        // shown immediately rather than waiting for the LiveKit push (which, per finding
                        // 7, WILL also arrive, but timing is not guaranteed, see file KDoc "D8").
                        if (!wasStreaming && !streamBannerAcknowledged) streamBanner.show()
                        notifySuccess(tr("Live-Stream wird gestartet."))
                    }
                }
            }
        }
    }

    fun onStreamPauseClicked() {
        val stream = activeStreamDto ?: return
        val labels = stream.targets.joinToString(", ") { it.label }
        pauseStreamConfirmDialog(labels) {
            val btn = streamPauseButton ?: return@pauseStreamConfirmDialog
            btn.disabled = true
            AppScope.launch {
                val result = guarded { rpcService<IConferenceStreamingService>().pauseStream(stream.id) }
                btn.disabled = false
                if (result != null) {
                    activeStreamDto = result
                    updateStreamDetailLine()
                    updateStreamButtonsVisibility()
                    notifyInfo(tr("Stream unterbrochen."))
                }
            }
        }
    }

    fun onStreamResumeClicked() {
        val stream = activeStreamDto ?: return
        resumeStreamConfirmDialog {
            val btn = streamResumeButton ?: return@resumeStreamConfirmDialog
            // D6: a real, visible "in flight" state while the NEW egress connects -- never an
            // instant, silently-optimistic jump back to "Live-Stream läuft".
            btn.disabled = true
            btn.text = tr("Stream wird fortgesetzt …")
            AppScope.launch {
                val result = guarded { rpcService<IConferenceStreamingService>().resumeStream(stream.id) }
                btn.disabled = false
                btn.text = tr("Stream fortsetzen")
                if (result != null) {
                    activeStreamDto = result
                    updateStreamDetailLine()
                    updateStreamButtonsVisibility()
                    notifySuccess(tr("Stream wird fortgesetzt …"))
                }
            }
        }
    }

    fun onStreamStopClicked() {
        val stream = activeStreamDto ?: return
        val labels = stream.targets.joinToString(", ") { it.label }
        stopStreamConfirmDialog(labels) {
            val group = moderation ?: return@stopStreamConfirmDialog
            group.setStreamBusy(true)
            AppScope.launch {
                val result = guarded { rpcService<IConferenceStreamingService>().stopStream(stream.id) }
                group.setStreamBusy(false)
                if (result != null) {
                    activeStreamDto =
                        if (result.status == ConferenceStreamStatus.ENDED || result.status == ConferenceStreamStatus.FAILED) {
                            null
                        } else {
                            result
                        }
                    updateStreamDetailLine()
                    updateStreamButtonsVisibility()
                    if (activeStreamDto == null) {
                        streamBanner.hide()
                        streamBannerAcknowledged = false
                    }
                    notifySuccess(tr("Live-Stream wird beendet."))
                }
            }
        }
    }

    // The handlers exist now: wire the bar's moderation group and the sheet's pause/resume buttons (V1.9.66).
    recordClick = { onRecordButtonClicked() }
    streamClick = {
        when (conferenceStreamToggleAction(activeStreamDto?.status)) {
            StreamToggleAction.OPEN_START_DIALOG -> onStreamStartClicked()
            StreamToggleAction.CONFIRM_STOP -> onStreamStopClicked()
            StreamToggleAction.NONE -> Unit
        }
    }
    streamPauseButton?.onClick { onStreamPauseClicked() }
    streamResumeButton?.onClick { onStreamResumeClicked() }

    // D14/D11: invisible, not disabled-and-confusing, when unconfigured -- and the reason
    // getActiveRecording is never called before this check: it THROWS ConflictException when
    // recording is unconfigured server-side (see file KDoc "D14"). Also hides/shows the WHOLE
    // recording toggle (`ConferenceModerationGroup.setRecordingAvailable`), so a plain participant (for whom the
    // group was never created, `canModerate == false`) is unaffected.
    suspend fun refreshRecordingState() {
        val availability = guarded { rpcService<IConferenceRecordingService>().getRecordingAvailability() }
        recordingAvailable = availability?.enabled == true
        recordingStateKnown = true
        moderation?.setRecordingAvailable(canModerate && recordingAvailable)
        if (!recordingAvailable) {
            activeRecordingDto = null
            updateRecordButtonLabel()
            updateRecordingDetailLine()
            updateSecretBallotBanner()
            return
        }
        // Role: MEMBER+ -- every participant, not only the moderator, may see who is recording and
        // since when (see IConferenceRecordingService.getActiveRecording KDoc "everyone in the room
        // has a legal right to know").
        val recordings = guarded { rpcService<IConferenceRecordingService>().getActiveRecording(room.id) }
        activeRecordingDto = recordings?.singleOrNull()
        updateRecordingDetailLine()
        updateRecordButtonLabel()
        updateSecretBallotBanner()
    }
    refreshRecordingStateRef = { refreshRecordingState() }

    // Wave 3 -- mirrors [refreshRecordingState] exactly, for the independent streaming availability
    // gate (D11): [IConferenceStreamingService.getStreamingAvailability] never throws, but
    // `getActiveStream`/`listStreamTargets` DO throw `ConflictException` when streaming is
    // unconfigured -- so this function checks availability FIRST, same discipline.
    suspend fun refreshStreamState() {
        val availability = guarded { rpcService<IConferenceStreamingService>().getStreamingAvailability() }
        streamingAvailable = availability?.enabled == true
        streamMaxDestinations = availability?.maxDestinations ?: streamMaxDestinations
        moderation?.setStreamingAvailable(canModerate && streamingAvailable)
        if (!streamingAvailable) streamSheetSection.hide()
        if (!streamingAvailable) {
            activeStreamDto = null
            updateStreamButtonsVisibility()
            updateStreamDetailLine()
            // Edge case (streaming got disabled server-side while this room's stream happened to be
            // paused for a secret ballot): the banner is driven from `activeStreamDto`, which this
            // branch nulls out WITHOUT going through `updateStreamButtonsVisibility()` below (the
            // buttons are already individually hidden above) -- hide it explicitly so it cannot get
            // stranded visible.
            streamStateSink(null, null)
            updateSecretBallotBanner()
            return
        }
        // Role: MEMBER+, ACTIVE, GUEST, or FRIEND -- NEVER privilege-gated, same "everyone in the
        // room has a legal right to know" rule [IConferenceStreamingService.getActiveStream] KDoc establishes.
        val streams = guarded { rpcService<IConferenceStreamingService>().getActiveStream(room.id) }
        activeStreamDto = streams?.singleOrNull()
        updateStreamDetailLine()
        updateStreamButtonsVisibility()
        pollPaint()
    }

    /**
     * Wave 3, D8 -- the SOLE place [onRecordingStatusChanged]'s raw LiveKit push is acted on. The
     * pushed boolean is used PURELY as an instant "something changed, go check" trigger; it is
     * NEVER trusted as the badge's own source of truth (finding 7: LiveKit sets
     * `Room.isRecording` for a STREAMING-only egress too, which would otherwise show a false
     * "Aufzeichnung läuft" on every screen). Both [refreshRecordingState] and [refreshStreamState]
     * re-read SERVER state on every push -- including the synchronous "late-joiner seed" push
     * `LiveKitRoomSession.connect()` performs right after connecting (see that class's own KDoc),
     * which is also how a late joiner ends up seeing an already-accurate banner immediately (D4).
     *
     * The one-time notice banners fire on a LOCAL `null -> non-null` transition detected here
     * (before/after this function's own refresh calls) -- NOT on the raw pushed boolean, since one
     * push can be caused by either subsystem (or, rarely, both) changing at once.
     */
    suspend fun onMediaStatusPush() {
        // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- a breakout room is a physically SEPARATE
        // LiveKit room from the one recording/streaming ever runs against (see
        // network.lapis.cloud.shared.rpc.IConferenceBreakoutService KDoc "DSGVO/transparency"), so
        // this callback firing at all inside a breakout call would only ever reflect the (empty)
        // egress state of THAT breakout room -- refreshing recording/streaming state from it would
        // be meaningless at best. Recording/streaming badges/controls stay hidden entirely inside a
        // breakout call (the persistent disclosure line above is the honest substitute); the
        // moderator returns to Main to see/act on the real state.
        if (isBreakout) return
        val wasRecording = activeRecordingDto != null
        val wasStreaming = activeStreamDto != null
        refreshRecordingState()
        refreshStreamState()
        if (!wasRecording && activeRecordingDto != null && !recordingBannerAcknowledged) recordingBanner.show()
        if (wasRecording && activeRecordingDto == null) {
            recordingBanner.hide()
            recordingBannerAcknowledged = false
        }
        if (!wasStreaming && activeStreamDto != null && !streamBannerAcknowledged) streamBanner.show()
        if (wasStreaming && activeStreamDto == null) {
            streamBanner.hide()
            streamBannerAcknowledged = false
        }
        // V1.9.254: the start buttons show / drop the "room is paused" reason with the state
        updateRecordButtonLabel()
        updateStreamButtonsVisibility()
    }
    refreshCaptureStateRef = { onMediaStatusPush() }

    /**
     * Review-round-1 fix (2026-08-09) for the disclosed gap `CHANGELOG.md`'s Wave 2 entry and
     * `deploy/local/README.adoc`'s Troubleshooting table both flag ("in-call moderator button gets
     * stuck on a permanently disabled 'Aufzeichnung wird beendet …' label past the recording's
     * actual terminal state"), live-verified 2026-08-09.
     *
     * Root cause (see file KDoc "D1/D2"): [refreshRecordingState] only ever runs from inside the
     * `onRecordingStatusChanged` LiveKit-push handler below, which fires once per `RECORDING.
     * isRecording` true<->false transition. That flag flips `false` the moment the LAST track's
     * egress ends -- well before `RecordingPoller`'s own `STOPPING -> PROCESSING -> READY`/`FAILED`
     * composition phase (seconds to minutes) actually finishes. Nothing ever refreshes the button
     * again after that one push, so whatever snapshot it captured (often still `STOPPING`) sticks
     * forever.
     *
     * This periodic poll is the follow-up signal the design review's own README candidate fix asked
     * for ("a light periodic `refreshRecordingState()` poll while a recording is non-terminal,
     * stopped once terminal"), refined in one respect: [refreshRecordingState]'s own
     * `getActiveRecording` call is not enough on its own, because it (deliberately, server-side --
     * see `ACTIVE_RECORDING_STATUSES`) only ever returns `RECORDING`/`STOPPING` rows; once the
     * poller advances a row to `PROCESSING`, `getActiveRecording` silently stops returning it at
     * all. This loop instead falls back to `listRecordings(room.id)` (no status filter server-side)
     * to find the SAME recording id and read its true, possibly-terminal status.
     *
     * Deliberately NOT run through `guarded {}` -- that wrapper shows a user-facing error toast per
     * failed call (see `AppState.kt` KDoc "every screen's data-loading/mutating coroutine goes
     * through this wrapper"), correct for a user-initiated action but wrong for a silent background
     * poll: a transient network hiccup would otherwise re-toast on every tick for as long as the
     * hiccup lasts. Failures here are swallowed and simply retried on the next tick.
     *
     * Interval matches the README's own suggested 15-30s cadence (chosen at the lower end -- the
     * server-side poller's own default tick is 10s, see `ConferenceRecordingConfig
     * .DEFAULT_POLL_INTERVAL_SECONDS`, so polling much slower than that would just add needless
     * extra latency on top of it). Runs for the coroutine's own un-cancelled lifetime (same posture
     * as every other `AppScope.launch` in this function) but self-terminates the moment
     * `connectionState` reaches [ConferenceConnectionState.Ended] (Wave 4, D10 -- replaces the Wave
     * 1-3 `leftCall` boolean), on any exit path (Verlassen, Für alle beenden, `onDisconnected`).
     *
     * Known residual gap, not closed by this fix: `listRecordings`' access-level filter
     * (`ConferenceRecordingAccess.mayAccess`) can hide a recording from a moderator who is neither
     * its starter nor privileged enough for its `accessLevel` (e.g. a plain room-creator moderator
     * stopping another BOARD/ADMIN member's `ADMIN_ONLY` recording) -- for that narrow case the
     * fallback lookup keeps coming back empty and the button stays exactly as stuck as before this
     * fix, never worse. Not root-caused/closed here, same "flagged, not silently worked around"
     * posture the rest of this wave's disclosed gaps already follow.
     */
    suspend fun pollInFlightRecordingStatus() {
        // Bug fix (live user report, traced to a Wave 6 regression -- see `isLive()`'s own KDoc):
        // the ORIGINAL pre-Wave-6 guard was `connectionState !is Ended`, which correctly starts
        // this loop immediately (state is `Disconnected` at launch time, long before the FIRST
        // `session.connect(...)` ever resolves) and keeps it alive through `Resolving`. Wave 6
        // narrowed the guard to `isLive()` (Connected/Reconnecting only) to stop wasted RPC calls
        // during `Resolving` -- but since this coroutine is launched (see call site) BEFORE the
        // connect flow even starts, `connectionState` is ALWAYS `Disconnected` on the very FIRST
        // `while` check, so the loop body never ran even once, for the entire lifetime of EVERY
        // call, ever. Restored to `!is Ended` for the outer loop (so it starts immediately and
        // survives until the call genuinely ends) with the live-check now gating only the WORK
        // inside each tick (preserving Wave 6's actual intent: skip polling during `Resolving`).
        while (connectionState !is ConferenceConnectionState.Ended) {
            delay(CONFERENCE_RECORDING_POLL_INTERVAL_MS)
            if (!connectionState.isLive()) continue
            val stalled = activeRecordingDto?.takeIf { conferenceRecordingNeedsPoll(it.status) } ?: continue
            val resolved =
                try {
                    conferenceFindRecordingById(
                        // First page only, and that is sufficient: the list is newest-first and
                        // scoped to THIS room, so the recording this call is chasing (started
                        // moments ago, in this very call) can only be at the very front of it.
                        rpcService<IConferenceRecordingService>().listRecordings(ConferenceRecordingListQuery(roomId = room.id)).rows,
                        stalled.id,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    null
                }
            if (resolved == null || resolved.status == stalled.status) continue
            activeRecordingDto =
                when (resolved.status) {
                    ConferenceRecordingStatus.READY -> {
                        notifySuccess(tr("Aufzeichnung ist bereit."))
                        null
                    }
                    ConferenceRecordingStatus.FAILED -> {
                        notifyError(tr("Aufzeichnung fehlgeschlagen."))
                        null
                    }
                    else -> resolved
                }
            updateRecordingDetailLine()
            updateRecordButtonLabel()
        }
    }

    /**
     * Wave 3 -- the [pollInFlightRecordingStatus] pattern, applied to streaming's OWN, different
     * need: unlike recording's `getActiveRecording` (which stops returning a row once it advances
     * past `RECORDING`/`STOPPING`), [IConferenceStreamingService.getActiveStream] keeps returning
     * the row through the ENTIRE non-terminal lifecycle (`STARTING`/`LIVE`/`PAUSED`/`STOPPING`), so
     * a plain re-fetch of it is enough while polling is needed -- no `listStreams` fallback lookup
     * required for that half. [conferenceStreamNeedsPoll] decides "needed" from the WHOLE DTO, not
     * just the top-level status: per-target `PENDING` rows (D7's honest "Verbindung wird
     * hergestellt…" state, live-verified ~12s async LiveKit-connect window, see
     * [IConferenceStreamingService.startStream] KDoc) must keep polling even while the top-level
     * status is already steady-state `LIVE`.
     *
     * The ONE case [getActiveStream] cannot answer is "the stream just went ENDED/FAILED" -- once
     * terminal, [ACTIVE_STREAM_STATUSES][network.lapis.cloud.server.rpc.ConferenceStreamingService]
     * excludes the row entirely, so `getActiveStream` correctly starts returning EMPTY. That empty
     * result IS the terminal signal this loop needs -- but to also surface a sanitized
     * `failureReason` (rather than the stream simply vanishing with no explanation), this loop then
     * falls back to `listStreams(room.id)` ONE time, exactly mirroring
     * [conferenceFindRecordingById]'s own precedent via [conferenceFindStreamById].
     *
     * Runs for EVERY participant, not only the moderator (D7's honesty requirement is a
     * transparency guarantee for whoever is watching, not a moderator-only convenience) --
     * unconditionally launched below, same as [pollInFlightRecordingStatus]. Deliberately NOT run
     * through `guarded {}` for the same reason that function documents (a transient network hiccup
     * must not re-toast on every tick); self-terminates once `connectionState` reaches
     * [ConferenceConnectionState.Ended] (Wave 4, D10), same lifecycle.
     */
    suspend fun pollInFlightStreamStatus() {
        // Bug fix -- same Wave 6 regression as `pollInFlightRecordingStatus` (see that function's
        // own comment for the full mechanism): outer guard restored to `!is Ended` so this loop
        // actually starts before the first connect resolves; the live-check now only gates the
        // per-tick work.
        while (connectionState !is ConferenceConnectionState.Ended) {
            delay(conferenceStreamPollIntervalMs(activeStreamDto, secretBallotOpen()))
            if (!connectionState.isLive()) continue
            val current =
                activeStreamDto?.takeIf { conferenceStreamNeedsPollWithBallot(it, secretBallotOpen(), canManage = moderation != null) }
                    ?: continue
            val refreshed =
                try {
                    rpcService<IConferenceStreamingService>().getActiveStream(room.id).singleOrNull()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    null
                }
            if (refreshed != null) {
                if (refreshed != current) {
                    activeStreamDto = refreshed
                    updateStreamDetailLine()
                    updateStreamButtonsVisibility()
                }
                continue
            }
            // getActiveStream returned empty -- the stream reached ENDED/FAILED. One fallback
            // lookup to learn WHICH, and (if FAILED) the sanitized failureReason.
            val resolved =
                try {
                    conferenceFindStreamById(rpcService<IConferenceStreamingService>().listStreams(room.id), current.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    null
                }
            activeStreamDto = null
            streamBanner.hide()
            streamBannerAcknowledged = false
            updateStreamDetailLine()
            updateStreamButtonsVisibility()
            if (resolved?.status == ConferenceStreamStatus.FAILED) {
                notifyError(resolved.failureReason ?: tr("Live-Stream fehlgeschlagen."))
            } else {
                notifyInfo(tr("Live-Stream beendet."))
            }
        }
    }

    // Wave 6: pointless inside a breakout call -- see [onMediaStatusPush]'s own early-return comment.
    // `activeRecordingDto`/`activeStreamDto` stay `null` there forever, so both loops would just spin
    // doing nothing until `Ended`.
    if (!isBreakout) {
        AppScope.launch { pollInFlightRecordingStatus() }
        AppScope.launch { pollInFlightStreamStatus() }
    }

    // --- V1.4.19 Video-Resume-Watchdog (Bug: Kamerabild friert nach Klick auf "Mehr" ein) ----------
    // Chrome pausiert ein `<video>`, das länger als einen Task lang aus dem Dokument entfernt war
    // (HTML-Spec: "await a stable state", dann Pause, falls immer noch nicht im Dokument). Ein
    // KVision/snabbdom-Re-Render eines Vorfahren kann genau das auslösen -- die rohen Tile-/Stage-
    // Elemente hängen ausserhalb des Vnode-Baums (siehe `gridElement`/`stageElement`). Deshalb: die
    // Ursache wird in den `addAfterInsertHook`s unten beseitigt (Kinder des ersetzten Containers
    // werden im selben Task übernommen, `conferenceAdoptChildren`), und dieser Watchdog ist die
    // Absicherung, die jeden verbleibenden Fall (auch andere Ersetzungs-Ursachen) abfängt. Muss
    // textuell VOR `videoArea`, `applyConferenceGridReflow` und `applyPanelVisibility` stehen
    // (Kotlin: keine Vorwärtsreferenz auf lokale Funktionen).
    // V1.9.71: the body lives top-level in `ConferenceVideoLedger.kt` (the floating window runs it on its own stage).
    fun resumeStalledVideos(scope: org.w3c.dom.Element) = resumeStalledVideosIn(scope)

    // --- V1.2.9 Vollbildmodus: Video-Bereich, umschließt Bühne/Grid/Roster/Chat -----------------
    val videoArea = callPanel.vPanel(spacing = 10) { addCssClass("lapis-conference-video-area") }

    // --- V1.2.9 Vollbildmodus: Overlay-Controls-Ecke (Geschwister von gridDiv, NIEMALS Kind --
    // KVision/snabbdom-Re-Render-Grenze, siehe Datei-KDoc Zeilen 866-871) ---------------------------
    // Narrow viewports (< 768 px, same breakpoint as theme.css' `.lapis-conference-roster` bottom-sheet rule):
    // the roster is a full-screen `position: fixed` overlay there, so an OPEN roster hides every video tile
    // behind a mostly empty white page -- see conferenceInitialPanelState.
    val narrowQuery = window.matchMedia("(max-width: $CONFERENCE_NARROW_VIEWPORT_MEDIA_MAX_WIDTH)")
    var panelState = conferenceInitialPanelState(narrowViewport = narrowQuery.matches)
    val overlayControls = videoArea.hPanel(spacing = 4) { addCssClass("lapis-conference-video-overlay-controls") }
    val fullscreenButton =
        if (fullscreenApiAvailable()) {
            overlayControls.button("", icon = "fas fa-expand", style = ButtonStyle.OUTLINESECONDARY) { addCssClass("btn-sm") }
        } else {
            null
        }

    // V1.9.25 -- what a guest or friend sees while ballots run in the room: no panel, one calm line above the tiles.
    val guestVoteLine = if (!votingMember) renderGuestVotingStatusLine(videoArea) else null

    // --- V1.9.133 conference timer: the display sits above the tiles (never over a video), built ONCE as raw DOM (a 4 Hz countdown must not
    // go through a vnode patch) and mounted into an empty KVision host. A breakout call has no timer (its LiveKit room is another one).
    var openTimerDialogRef: () -> Unit = {}
    val timerPill = if (isBreakout) null else ConferenceTimerPill(isModerator = canModerate, onActivate = { openTimerDialogRef() })
    // registered BEFORE the host is added (addWithLifecycle): a hook added to an already rendered widget is the "late hook" trap
    if (timerPill != null) {
        videoArea.addWithLifecycle(
            io.kvision.html.Div(className = "lapis-conference-timer-host"),
            onInsert = { vnode ->
                val host = vnode.elm as? HTMLElement
                // an insert hook fires again when a re-render replaced the host: the pill moves along
                if (host != null && timerPill.element.parentNode !== host) host.appendChild(timerPill.element)
            },
        )
    }

    // --- V1.9.92 Best-Fit-Kachelraster, V1.9.115 umschaltbare Ansichten -----------------------------------------------------------
    // The tile size is no longer a CSS auto-fit guess but the answer of the pure `computeConferenceTileGrid` for the free area. This
    // function only MEASURES and WRITES NUMBERS as CSS variables on existing elements (`--lapis-tile-w`, `--lapis-tile-h`,
    // `--lapis-tiles-max-w` on the gallery, the large tile's and the strip's own size, `--lapis-rail-inset` on the area). It never
    // creates, moves or removes a node (V1.4.19: a <video> that leaves the document pauses -- moving is `applyConferenceGridReflow`'s job
    // and only that) and never touches the speaking mark. H comes from window values only, never from the area's own height (it grows
    // when `scrolls`, which would feed back into itself).
    var tileGridColumns: Int? = null
    var tileGridDisposed = false
    var tileGridFramePending = false
    var lastTileInputs: List<Double>? = null
    var lastViewLayout: ConferenceViewLayout? = null
    // `applyConferenceGridReflow` is declared further down (a local function cannot be referenced before its declaration)
    var reflowRef: () -> Unit = {}

    /** Writes the full-screen side rail's inset onto the area (it becomes padding, see theme.css) and answers it. */
    fun writeRailInset(area: HTMLElement): Double {
        val railVisible = panelState.rosterVisible() || panelState.chatVisible() || panelState.votingVisible()
        val inset = conferenceRailInset(railVisible, panelState.fullscreen, window.innerWidth.toDouble())
        val insetValue = "${inset}px"
        if (area.style.getPropertyValue("--lapis-rail-inset") != insetValue) area.style.setProperty("--lapis-rail-inset", insetValue)
        return inset
    }

    /** The free width of the tile area, net of its padding and of the rail. 0 before the area exists. */
    fun measureTileAreaWidth(): Double {
        val area = gridElement?.takeIf { it.isConnected } ?: return 0.0
        writeRailInset(area)
        val areaStyle = window.getComputedStyle(area)
        return (area.clientWidth - conferenceCssPx(areaStyle.paddingLeft) - conferenceCssPx(areaStyle.paddingRight)).coerceAtLeast(0.0)
    }

    fun applyTileGrid(force: Boolean = false) {
        if (tileGridDisposed) return
        val c = viewContainers ?: return
        val area = gridElement ?: return
        if (!c.gallery.isConnected || !area.isConnected) return
        val layout = lastViewLayout
        val bigMode = layout?.main != null
        val count = if (bigMode) 1 else c.gallery.childElementCount
        if (count == 0) return

        val areaStyle = window.getComputedStyle(area)
        val padY =
            conferenceCssPx(areaStyle.paddingTop) + conferenceCssPx(areaStyle.paddingBottom) +
                conferenceCssPx(areaStyle.borderTopWidth) + conferenceCssPx(areaStyle.borderBottomWidth)
        // the inset becomes padding of the area (theme.css): write it BEFORE measuring, so the measured width is already net of the rail
        val inset = writeRailInset(area)
        val width = area.clientWidth - conferenceCssPx(areaStyle.paddingLeft) - conferenceCssPx(areaStyle.paddingRight)

        val pagerHeight = if (c.pager.style.display != "none") c.pager.offsetHeight + CONFERENCE_TILE_GAP_PX else 0.0
        val stripShown = bigMode && c.stripRow.style.display != "none"
        val stripTileHeight = conferenceFilmstripTileHeight(width).toDouble()
        val stripBand = if (stripShown) stripTileHeight + CONFERENCE_TILE_GAP_PX else 0.0
        val panelElement = callPanel.getElement()
        val areaRect = area.getBoundingClientRect()
        val stageHeight =
            if (panelState.fullscreen && panelElement != null) {
                // V1.9.117: full screen reserves nothing below -- the control bar fades over the picture. The stage runs from the area's
                // top to the bottom of the fullscreen box (the panel's own client height, which also holds without the Fullscreen API).
                conferenceFullscreenStageHeight(
                    panelClientHeight = panelElement.clientHeight.toDouble(),
                    areaTopInViewport = areaRect.top,
                    panelTopInViewport = panelElement.getBoundingClientRect().top,
                    panelScrollTop = panelElement.scrollTop,
                )
            } else {
                val viewport = window.asDynamic().visualViewport
                val viewportHeight = (viewport?.height as? Double) ?: window.innerHeight.toDouble()
                // the call panel reserves `56px + safe-area + 12px` below its content for the fixed control bar (theme.css): the computed
                // padding is the one place the resolved `env(safe-area-inset-bottom)` can be read in pixels
                val reservedBelow = panelElement?.let { conferenceCssPx(window.getComputedStyle(it).paddingBottom) } ?: 0.0
                val bottomBar = if (reservedBelow >= 12.0) reservedBelow - 12.0 else 56.0
                conferenceTileAreaHeight(
                    viewportHeight = viewportHeight,
                    areaTop = areaRect.top + window.scrollY,
                    barHeight = bottomBar,
                    bottomPad = 12.0,
                )
            }
        val height = stageHeight - padY - pagerHeight - stripBand

        val modeCode = (if (bigMode) 1.0 else 0.0) + (if (layout?.main?.screenShare == true) 2.0 else 0.0) + (if (stripShown) 4.0 else 0.0)
        val inputs = listOf(count.toDouble(), width, height, inset, modeCode, stripTileHeight)
        val previous = lastTileInputs
        val unchanged =
            previous != null &&
                previous[0] == inputs[0] &&
                previous[3] == inputs[3] &&
                previous[4] == inputs[4] &&
                previous[5] == inputs[5] &&
                kotlin.math.abs(previous[1] - width) <= 2.0 &&
                kotlin.math.abs(previous[2] - height) <= 2.0
        if (!force && unchanged) return
        lastTileInputs = inputs

        fun setVar(
            element: HTMLElement,
            name: String,
            value: String,
        ) {
            if (element.style.getPropertyValue(name) != value) element.style.setProperty(name, value)
        }

        if (bigMode) {
            // one large tile (16:9 for a camera, the whole box for a shared screen) and, below it, the strip of 16:9 thumbnails
            val boxW = width.coerceAtLeast(1.0)
            val boxH = height.coerceAtLeast(CONFERENCE_TILE_MIN_WIDTH_PX * 9.0 / 16.0)
            val share = layout?.main?.screenShare == true
            val bigW: Double
            val bigH: Double
            if (share) {
                bigW = boxW
                bigH = boxH
            } else {
                bigW = kotlin.math.min(boxW, boxH * CONFERENCE_TILE_ASPECT)
                bigH = bigW / CONFERENCE_TILE_ASPECT
            }
            setVar(c.main, "--lapis-tile-w", "${kotlin.math.floor(bigW).toInt()}px")
            setVar(c.main, "--lapis-tile-h", "${kotlin.math.floor(bigH).toInt()}px")
            setVar(c.strip, "--lapis-tile-w", "${kotlin.math.floor(stripTileHeight * CONFERENCE_TILE_ASPECT).toInt()}px")
            setVar(c.strip, "--lapis-tile-h", "${stripTileHeight.toInt()}px")
            area.style.removeProperty("min-height")
            var child = c.main.firstElementChild
            while (child != null) {
                val small = bigW < CONFERENCE_TILE_SMALL_WIDTH_PX
                if (child.classList.contains(CONFERENCE_TILE_SMALL_CLASS) != small) child.classList.toggle(CONFERENCE_TILE_SMALL_CLASS)
                child = child.nextElementSibling
            }
            var stripChild = c.strip.firstElementChild
            while (stripChild != null) {
                if (!stripChild.classList.contains(CONFERENCE_TILE_SMALL_CLASS)) stripChild.classList.add(CONFERENCE_TILE_SMALL_CLASS)
                stripChild = stripChild.nextElementSibling
            }
            return
        }

        val grid =
            computeConferenceTileGrid(
                count,
                width,
                height,
                gap = CONFERENCE_TILE_GAP_PX,
                previousColumns = tileGridColumns,
                minTileWidth = CONFERENCE_TILE_MIN_WIDTH_PX,
            )
        if (grid.columns == 0) return
        tileGridColumns = grid.columns
        setVar(c.gallery, "--lapis-tile-w", "${grid.tileWidth}px")
        setVar(c.gallery, "--lapis-tile-h", "${grid.tileHeight}px")
        setVar(c.gallery, "--lapis-tiles-max-w", "${grid.columns * grid.tileWidth + CONFERENCE_TILE_GAP_PX * (grid.columns - 1)}px")
        // when the floor took effect the area is taller than the window: it may grow, the page scrolls (R59: no scroller of its own)
        if (grid.scrolls) area.style.setProperty("min-height", "${height + padY}px") else area.style.removeProperty("min-height")
        val small = grid.tileWidth < CONFERENCE_TILE_SMALL_WIDTH_PX
        var child = c.gallery.firstElementChild
        while (child != null) {
            if (child.classList.contains(CONFERENCE_TILE_SMALL_CLASS) != small) child.classList.toggle(CONFERENCE_TILE_SMALL_CLASS)
            child = child.nextElementSibling
        }
    }

    /** At most one recomputation per frame, however many resize events a drag of the window fires. */
    fun scheduleTileGrid() {
        if (tileGridDisposed || tileGridFramePending) return
        tileGridFramePending = true
        window.requestAnimationFrame {
            tileGridFramePending = false
            applyTileGrid()
        }
    }

    val tileGridObserver = ResizeObserver { _, _ -> scheduleTileGrid() }
    val tileGridResizeListener: (Event) -> Unit = { scheduleTileGrid() }
    window.addEventListener("resize", tileGridResizeListener)
    window.asDynamic().visualViewport?.addEventListener("resize", tileGridResizeListener)
    narrowQuery.asDynamic().addEventListener("change", tileGridResizeListener)

    fun disposeTileGrid() {
        tileGridDisposed = true
        tileGridObserver.disconnect()
        window.removeEventListener("resize", tileGridResizeListener)
        window.asDynamic().visualViewport?.removeEventListener("resize", tileGridResizeListener)
        narrowQuery.asDynamic().removeEventListener("change", tileGridResizeListener)
    }

    // --- Tile area (the gallery, the large tile, the strip, the pager and the parking container; V1.9.115) ----------------------
    // The screen share is a tile of its own (`shareTile`, see `showScreenShareStage`), placed by the same view logic as a camera.
    val gridDiv =
        videoArea.div {
            addCssClasses("border rounded lapis-conference-grid")
        }
    // `gridElement` holds the containers of `ConferenceViewStage`, built ONCE here (never recreated by `applyConferenceGridReflow` below
    // -- same "grab once, mutate forever" discipline this file already documents for `gridElement` itself).
    gridDiv.addAfterInsertHook { vnode ->
        val root = (vnode.elm as? HTMLElement) ?: return@addAfterInsertHook
        val previousRoot = gridElement
        gridElement = root
        if (previousRoot != null && previousRoot !== root && viewContainers != null) {
            // V1.4.19 -- der Grid-Container wurde von einem Re-Render ersetzt (Hook feuert erneut).
            // Die bestehenden Container (samt aller Tiles/Videos) SYNCHRON im selben Task in den
            // neuen Root umziehen, statt leere neue anzulegen und die alten Tiles erst beim
            // nächsten 2-s-Sweep nachzufüllen (Chrome pausiert ein `<video>`, das länger als einen
            // Task ausgehängt ist).
            conferenceAdoptChildren(oldRoot = previousRoot, newRoot = root)
            resumeStalledVideos(root)
            // the variables live on the adopted containers; the new area needs its own observer and the rail variable at once
            tileGridObserver.observe(root)
            lastTileInputs = null
            applyTileGrid(force = true)
            return@addAfterInsertHook
        }
        viewContainers =
            ConferenceViewStage.create(
                root,
                ConferenceViewStageHandlers(
                    onPage = { delta ->
                        viewController.turnPage(delta)
                        reflowRef()
                    },
                    onStripPage = { delta ->
                        viewController.turnStripPage(delta)
                        reflowRef()
                    },
                    onStripTile = { key -> pinHandler(key) },
                ),
            )
        tileGridObserver.observe(root)
    }

    /** Smaller fonts and badges on a thumbnail of the strip, the normal ones everywhere else (the sizes themselves are CSS variables). */
    fun setTileZoneStyle(
        entry: ConferenceTileEntry,
        thumbnail: Boolean,
    ) {
        val (initialsFontPx, badgeFontPx, badgePadding) = if (thumbnail) Triple(16, 10, "1px 4px") else Triple(28, 12, "2px 6px")
        entry.mediaSlot.style.setProperty("font-size", "${initialsFontPx}px")
        entry.nameBadge.style.setProperty("font-size", "${badgeFontPx}px")
        entry.nameBadge.style.setProperty("padding", badgePadding)
    }

    /** The accessible name of the bar's view button and the icon of the current view (called after every layout). */
    var viewControlsSink: (ConferenceViewLayout) -> Unit = {}

    /** What the view announces by itself (a pinned person left, a share changed the view); wired to the live region once it exists. */
    var viewNoticeSink: (ConferenceViewNotice) -> Unit = {}

    /** The pin toggles follow the pinned person and the names (called after every layout). */
    fun refreshPinButtons() {
        val pinned =
            if (viewController.state.chosen ==
                network.lapis.cloud.shared.conference.ConferenceView.PINNED
            ) {
                viewController.state.pinnedId
            } else {
                null
            }
        for (entry in tiles.values) {
            val pin = entry.pinButton ?: continue
            val isPinned = entry.identity == pinned
            val label = if (isPinned) gettext("%1 lösen", entry.displayName) else gettext("%1 anheften", entry.displayName)
            if (pin.getAttribute("aria-pressed") != isPinned.toString()) pin.setAttribute("aria-pressed", isPinned.toString())
            if (pin.getAttribute("aria-label") != label) pin.setAttribute("aria-label", label)
        }
    }

    /**
     * Wave 4, D3 (V1.9.115: rewritten) -- the ONE place tiles are actually re-parented/restyled. The layout comes from the pure
     * `computeConferenceViewLayout` (gallery pages, speaker large, pinned, screen share large); re-parenting an EXISTING node moves it
     * (no clone/recreate), and only when its place really changed. A SYNCHRONOUS move within one task does not pause a `<video>` (V1.4.19:
     * the browser only pauses one that is still outside the document after "await a stable state"). Called from [ensureTile]/
     * [removeTile] (a join/leave reflows at once), from user choices, from the beat of the speaker views and from the periodic sweep
     * below -- NEVER directly from the raw `onActiveSpeakersChanged` push (those only feed timestamps and the smoothing, see file KDoc "D3").
     */
    fun applyConferenceGridReflow() {
        val c = viewContainers ?: return
        val width = measureTileAreaWidth()
        val hasVideo = LinkedHashMap<String, Boolean>()
        for (entry in tiles.values) hasVideo[entry.identity] = entry.hasCamera
        val layout = viewController.layout(hasVideo = hasVideo, areaWidthPx = width, nowMs = Clock.System.now().toEpochMilliseconds())
        val previousLayout = lastViewLayout
        lastViewLayout = layout

        // the strip: as many 16:9 thumbnails as fit between the two arrows
        val thumbWidth = conferenceFilmstripTileHeight(width) * CONFERENCE_TILE_ASPECT
        val capacity = ((width - 2 * CONFERENCE_PAGER_BUTTON_PX + CONFERENCE_TILE_GAP_PX) / (thumbWidth + CONFERENCE_TILE_GAP_PX)).toInt()
        val (visible, stripPage, stripPages) = conferenceStripSlice(layout.strip, capacity, viewController.stripPage)
        viewController.setStripPage(stripPage)

        val shareElement = shareTile?.element
        val moved =
            ConferenceViewStage.apply(
                c = c,
                layout = layout,
                strip = ConferenceStripState(visible, stripPage, stripPages),
                elementOf = { tile ->
                    if (tile.screenShare) {
                        shareTile?.takeIf { it.identity == "${tile.identity}#screen" }?.element
                    } else {
                        tiles[tile.identity]
                            ?.element
                    }
                },
                allTiles = tiles.values.map { it.element } + listOfNotNull(shareElement),
                stripNames = { tile -> tiles[tile.identity]?.displayName.orEmpty() },
            )
        for (entry in tiles.values) setTileZoneStyle(entry, thumbnail = entry.element.parentNode === c.strip)
        shareTile?.let { setTileZoneStyle(it, thumbnail = it.element.parentNode === c.strip) }
        // V1.4.19 -- ein frisch (wieder) eingehängtes Tile: pausierte Videos sofort anstossen.
        if (moved) resumeStalledVideos(c.gallery.parentElement ?: c.gallery)
        refreshPinButtons()
        viewControlsSink(layout)
        viewController.takeNotice()?.let { viewNoticeSink(it) }
        // V1.9.92: ONCE at the end, and only for the tile grid (the observer triggers `applyTileGrid`, never this function)
        applyTileGrid(force = moved || previousLayout?.effectiveView != layout.effectiveView || previousLayout?.main != layout.main)
        ConferenceDock.notifyMediaChanged()
    }

    reflowRef = ::applyConferenceGridReflow

    // Required change 1 (design review): the SOLE trigger for `applyConferenceGridReflow` on a
    // steady cadence -- decoupled from raw `RoomEvent.ActiveSpeakersChanged` pushes, which fire on
    // sub-second speaking-level transitions and would otherwise strobe the grid at 25-person scale
    // (see file KDoc "D3"). Mirrors [pollInFlightRecordingStatus]'s own shape/lifecycle exactly.
    suspend fun sweepGridReflow() {
        // Bug fix (live user report -- own video tile never appeared, root cause traced here): same
        // Wave 6 regression as `pollInFlightRecordingStatus` (see that function's own comment for
        // the full mechanism). This is the loop whose breakage the user actually hit -- launched at
        // the top of `enterCall`, its outer `while (connectionState.isLive())` was `false` on the
        // very first check (state is still `Disconnected`, long before `session.connect(...)`
        // resolves), so the coroutine exited immediately and this sweep NEVER ran, for the entire
        // lifetime of every call, ever -- meaning the local tile placed by `ensureTile`'s own
        // one-shot `applyConferenceGridReflow()` call earlier in `enterCall` had exactly one chance
        // to land (a genuine race against `gridDiv`'s `addAfterInsertHook`, which may not have fired
        // yet) with no periodic self-heal behind it. Restored to `!is Ended` so the sweep starts
        // immediately and keeps correcting the grid for the whole call.
        while (connectionState !is ConferenceConnectionState.Ended) {
            delay(CONFERENCE_GRID_REFLOW_SWEEP_INTERVAL_MS)
            if (connectionState.isLive()) {
                applyConferenceGridReflow()
                applyTileGrid() // V1.9.92: safety net for a missed resize / a changed header height
            }
        }
    }
    AppScope.launch { sweepGridReflow() }

    // V1.9.115 -- the beat of the speaker views: while somebody speaks and the view follows the speaker, the smoothing is fed every 250 ms
    // (a claim matures although LiveKit reports nothing new) and the layout is re-evaluated. Runs ONLY then; every leave path stops it
    // through `stopSpeakingTick` (which calls `stopViewBeat`).
    var viewBeatHandle: Int? = null

    fun stopViewBeat() {
        viewBeatHandle?.let { window.clearInterval(it) }
        viewBeatHandle = null
    }

    fun ensureViewBeat() {
        if (viewBeatHandle != null || !viewController.needsBeat()) return
        viewBeatHandle =
            window.setInterval({
                if (connectionState is ConferenceConnectionState.Ended || !viewController.needsBeat()) {
                    stopViewBeat()
                } else {
                    applyConferenceGridReflow()
                }
            }, CONFERENCE_VIEW_BEAT_MS.toInt())
    }

    // V1.9.115 -- the view switcher: the popover over the bar (and, through the twin, from the "Mehr" sheet), a user choice, a pin.
    fun onUserChoseView(view: network.lapis.cloud.shared.conference.ConferenceView) {
        viewController.choose(view)
        ConferenceViewStore.write(viewController.storageValue())
        ensureViewBeat()
        applyConferenceGridReflow()
        if (view == network.lapis.cloud.shared.conference.ConferenceView.PINNED && viewController.state.pinnedId == null) {
            notices.announce(gettext("Es ist niemand sonst im Raum, den Sie anheften könnten."), assertive = false)
        }
    }
    val viewPopover = ConferenceViewPopover(callPanel, viewButton) { view -> onUserChoseView(view) }
    viewButton.onClick { viewPopover.toggle() }

    // --- V1.9.127 reactions: the menu over the bar, the flood guards, the transient emoji on the tiles. A reaction is a peer packet; the
    // server never sees it. The own reaction is shown at once (LiveKit does not echo a packet to its sender).
    val reactionSendThrottle = ConferenceReactionSendThrottle { window.performance.now() }
    val reactionReceiveGuard = ConferenceReactionReceiveGuard({ window.performance.now() })
    var sendReactionRef: suspend (ConferenceReaction) -> Unit = {}

    fun showReaction(
        identity: String,
        reaction: ConferenceReaction,
    ) {
        tiles[identity]?.let { showReactionInLayer(it.reactionLayer, reaction) }
    }
    val reactionPopover =
        ConferenceReactionPopover(
            callPanel = callPanel,
            trigger = reactButton,
            onChoose = { reaction ->
                if (roomReactionsEnabled && reactionSendThrottle.tryEvent()) {
                    showReaction(joinToken.identity, reaction)
                    AppScope.launch { runCatching { sendReactionRef(reaction) } }
                }
            },
            onDisabledClick = { notices.announce(gettext("Reaktionen sind in diesem Raum ausgeschaltet."), assertive = false) },
        )
    reactionPopover.setEnabled(roomReactionsEnabled)
    reactionsEnabledSink = { enabled -> reactionPopover.setEnabled(enabled) }
    reactButton.onClick { reactionPopover.toggle() }
    pinHandler = { key ->
        val identity = key.removeSuffix("#screen")
        val state = viewController.state
        if (state.chosen == network.lapis.cloud.shared.conference.ConferenceView.PINNED && state.pinnedId == identity) {
            viewController.unpin()
        } else {
            viewController.pin(identity)
        }
        ConferenceViewStore.write(viewController.storageValue())
        ensureViewBeat()
        applyConferenceGridReflow()
    }
    viewControlsSink = { layout ->
        viewButton.icon = actionIconClasses(conferenceViewIcon(layout.effectiveView))
        viewButton.setDynamicA11yTitle(gettext("Ansicht (aktuell: %1)", conferenceViewLabel(layout.effectiveView)))
        viewPopover.group.update(layout.effectiveView, viewController.shareActive())
    }
    viewNoticeSink = { notice ->
        when (notice) {
            ConferenceViewNotice.PinnedLeft ->
                notices.announce(gettext("Die angeheftete Person hat den Raum verlassen. Ansicht: Sprecher groß."), assertive = false)
            is ConferenceViewNotice.ViewChanged ->
                notices.announce(gettext("Ansicht: %1", conferenceViewLabel(notice.view)), assertive = false)
        }
    }

    // V1.4.19 -- Video-Resume-Watchdog-Schleife (Absicherung, siehe `resumeStalledVideos`). Bewusst
    // `!is Ended` statt `isLive()` als Schleifenbedingung: dieselbe Wave-6-Regression wie bei
    // `sweepGridReflow` (der Zustand ist vor `session.connect(...)` noch `Disconnected`, ein
    // `isLive()`-Guard würde die Schleife sofort beenden). Endet mit dem Call; sucht nur unterhalb
    // von `callPanel`, nie im ganzen `document`.
    suspend fun sweepVideoWatchdog() {
        while (connectionState !is ConferenceConnectionState.Ended) {
            delay(CONFERENCE_VIDEO_WATCHDOG_INTERVAL_MS)
            if (connectionState.isLive()) callPanel.getElement()?.let { el -> resumeStalledVideos(el) }
        }
    }
    AppScope.launch { sweepVideoWatchdog() }

    // --- Participant roster (live, driven by the same RoomEvent stream as the tiles) --------------
    // V1.2.9: erstmals togglebar (D7) -- Default im Normalmodus bleibt OFFEN (Julie Zhuo: kein
    // Bestandsnutzer verliert beim Update schweigend eine Information, die er seit V1.0 hat).
    val rosterPanel = videoArea.vPanel(spacing = 4) { addCssClass("lapis-conference-roster") }
    rosterPanel.h2(tr("Teilnehmende")) { addCssClasses("h6 mt-2") }
    // V1.9.108: "Alle stummschalten" at the head of the roster, always there for the moderation (disabled with a reason while nobody has
    // an open microphone). The confirmation shows the SERVER's count (it knows who is BOARD/ADMIN); the roster only enables the button.
    val muteAllControl =
        if (canModerate) {
            ConferenceMuteAllControl(rosterPanel) {
                AppScope.launch {
                    val count = guarded { rpcService<IConferenceModerationService>().estimateMuteAll(room.id) } ?: return@launch
                    if (count == 0) {
                        notifySuccess(tr("Niemand hat ein offenes Mikrofon."))
                        return@launch
                    }
                    conferenceMuteAllDialog(count) {
                        AppScope.launch {
                            val muted = guarded { rpcService<IConferenceModerationService>().muteAll(room.id) }
                            if (muted !=
                                null
                            ) {
                                notifySuccess(ngettext("%1 Person stummgeschaltet.", "%1 Personen stummgeschaltet.", muted, muted))
                            }
                        }
                    }
                }
            }
        } else {
            null
        }
    // --- V1.9.127 raised hands ("Wortmeldungen"): the server keeps the order, this block shows it (bar button with the own place, a badge on
    // the tile, a mark in the roster, the numbered list above the roster, the mini bar). An event guest without an account has no RPC
    // access: they SEE the list (the server sends it to them) but the button is switched off with the reason.
    val isEventGuestCaller = joinToken.identity.startsWith("evg-")
    var handController: ConferenceHandController? = null
    var refreshHandUi: () -> Unit = {}
    val handAnnouncePreference = HandAnnouncePreference()
    val handsPanel =
        if (isBreakout) {
            null
        } else {
            ConferenceHandQueuePanel(
                parent = rosterPanel,
                canModerate = canModerate,
                preference = handAnnouncePreference,
                onLowerOf = { identity -> AppScope.launch { handController?.lowerOf(identity) } },
                onLowerAll = {
                    val count = handController?.order?.size ?: 0
                    if (count > 0) conferenceLowerAllHandsDialog(count) { AppScope.launch { handController?.lowerAll() } }
                },
            )
        }
    if (!isBreakout) {
        handController =
            ConferenceHandController(
                self = joinToken.identity,
                gateway =
                    object : ConferenceHandGateway {
                        // the own raise and the periodic read are quiet (the controller says what failed); the moderation's actions toast
                        override suspend fun raise() = quietly { rpcService<IConferenceHandService>().raiseHand(room.id) }

                        override suspend fun lower() = guarded { rpcService<IConferenceHandService>().lowerHand(room.id) }

                        override suspend fun queue() =
                            if (isEventGuestCaller) null else quietly { rpcService<IConferenceHandService>().handQueue(room.id) }

                        override suspend fun lowerOf(identity: String) =
                            guarded { rpcService<IConferenceHandService>().lowerHandOf(room.id, identity) }

                        override suspend fun lowerAll() = guarded { rpcService<IConferenceHandService>().lowerAllHands(room.id) }
                    },
                scope = AppScope,
                onChanged = { refreshHandUi() },
                announceSelf = { notices.announce(it, assertive = false) },
                announceModerators = { notices.announce(it, assertive = false) },
                notifyError = { notifyError(it) },
                isModerator = canModerate,
                announceEnabled = { handAnnouncePreference.isOn() },
                nameOf = { identity -> tiles[identity]?.displayName ?: gettext("Unbekannt") },
                throttle = HandAnnouncementThrottle({ window.performance.now() }),
            )
    }
    val rosterList = rosterPanel.vPanel(spacing = 4) { addCssClasses("border rounded p-2") }

    // --- V1.9.133 conference timer (display only): the server keeps the state, this block shows it (pill above the tiles, chip in the mini
    // bar and the floating window, the moderator's dialog, the polite live region, the one gong). An event guest without an account has no
    // RPC: they SEE the timer (the server sends it to them) but never read or control it.
    var timerController: ConferenceTimerController? = null
    var timerDialog: ConferenceTimerDialog? = null
    var lastTimerTrigger: HTMLElement? = null
    var refreshTimerUi: () -> Unit = {}
    if (!isBreakout) {
        timerController =
            ConferenceTimerController(
                gateway =
                    object : ConferenceTimerGateway {
                        override suspend fun start(seconds: Int) =
                            timerGuarded { rpcService<IConferenceTimerService>().startTimer(room.id, seconds) }

                        override suspend fun pause() = timerGuarded { rpcService<IConferenceTimerService>().pauseTimer(room.id) }

                        override suspend fun resume() = timerGuarded { rpcService<IConferenceTimerService>().resumeTimer(room.id) }

                        override suspend fun stop() = timerGuarded { rpcService<IConferenceTimerService>().stopTimer(room.id) }

                        override suspend fun extend(seconds: Int) =
                            timerGuarded { rpcService<IConferenceTimerService>().extendTimer(room.id, seconds) }

                        // the periodic read is quiet (a failed read leaves the picture as it was)
                        override suspend fun state() =
                            if (isEventGuestCaller) null else quietly { rpcService<IConferenceTimerService>().timerState(room.id) }
                    },
                scope = AppScope,
                perfNow = { window.performance.now() },
                onChanged = { refreshTimerUi() },
                announce = { timerPill?.announce(it) },
                gong = { runCatching { if (ConferenceTimerGong.preference.isOn()) joinLeaveSoundPlayer.playTimerGong() } },
                startTicker = { periodMs, tick ->
                    val handle = window.setInterval({ tick() }, periodMs)
                    val stopTicker: () -> Unit = { window.clearInterval(handle) }
                    stopTicker
                },
                isModerator = canModerate,
                isEventGuest = isEventGuestCaller,
            )
        if (canModerate) {
            val controller = checkNotNull(timerController)
            val dialog = ConferenceTimerDialog(controller, AppScope) { lastTimerTrigger }
            timerDialog = dialog
            openTimerDialogRef = {
                lastTimerTrigger = timerPill?.timerElement
                dialog.open()
            }
            timerToggleButton?.onClick {
                lastTimerTrigger = timerToggleButton.getElement()
                dialog.open()
            }
        }
    }
    refreshTimerUi = redraw@{
        val controller = timerController ?: return@redraw
        val display = controller.display()
        timerPill?.render(display)
        timerDialog?.refresh()
        val chip = dockTimerOf(display)
        if (chip != dockTimer) {
            dockTimer = chip
            publishDock()
        }
    }
    // a hidden tab throttles timers: when the tab is shown again the countdown is re-anchored on the server's clock
    val timerVisibilityListener: (Event) -> Unit = {
        if (document.asDynamic().visibilityState == "visible") AppScope.launch { timerController?.resync() }
    }
    document.addEventListener("visibilitychange", timerVisibilityListener)

    // Redraws everything that shows the raised hands from the controller's state. Cheap guards inside; the roster rebuild is the one cost.
    refreshHandUi = redraw@{
        val controller = handController ?: return@redraw
        if (isEventGuestCaller) {
            handControl?.button?.let { it.disabled = true }
        } else {
            handControl?.apply(raised = controller.selfRaised, position = controller.selfPosition, busy = controller.busy)
        }
        val raised = controller.order.toSet()
        for (entry in tiles.values) {
            val up = entry.identity in raised
            toggleHandBadge(entry.handBadge, up)
            entry.element.classList.toggle(CONFERENCE_TILE_HAND_CLASS, up)
        }
        // V1.9.253: raised hands go first; a re-layout only when the list really changed (this redraw also runs for other changes)
        if (viewController.setRaisedHands(controller.order)) applyConferenceGridReflow()
        handsPanel?.render(controller.order) { identity -> tiles[identity]?.displayName }
        dockHandRaisedSelf = controller.selfRaised
        dockRaisedHandsCount = raised.size.takeIf { it > 0 }
        refreshRosterRef()
        publishDock()
    }
    handControl?.button?.let { button ->
        if (isEventGuestCaller) {
            // a guest without an account cannot reach the RPC: the button says why instead of failing
            val reason = resolvedAttributeText(tr("Für Gäste ohne Konto nicht verfügbar"))
            button.setAttrIfChanged("aria-label", reason)
            button.setAttrIfChanged("title", reason)
            button.disabled = true
        } else {
            button.onClick { AppScope.launch { handController?.toggleSelf() } }
        }
    }
    // The broadcast of the server can get lost: while the own hand is up or the roster is open, the queue is read once a minute.
    AppScope.launch {
        while (connectionState !is ConferenceConnectionState.Ended) {
            delay(CONFERENCE_HAND_RESYNC_MS.toLong())
            val controller = handController ?: continue
            if (connectionState.isLive() && !isEventGuestCaller && (controller.selfRaised || panelState.rosterVisible())) {
                controller.resync()
            }
        }
    }

    // --- Collapsible chat side panel (D7: off by default) ------------------------------------------
    val chatPanel = videoArea.vPanel(spacing = 6) { addCssClasses("border rounded p-2 lapis-conference-chat") }
    chatPanel.hide()
    chatPanel.h2(tr("Chat")) { addCssClass("h6") }
    val chatLog =
        chatPanel.div {
            addCssClasses("small lapis-conference-chat-log")
            setAttribute("tabindex", "0")
            setAttribute("role", "log")
            setAttribute("aria-label", gettext("Chat"))
        }
    // V1.9.66 -- the same chat input row as the encounter room (`lapisChatComposer`): a field without a visible label and an icon-only
    // send button as high as the field. Enter sends (an IME composition Enter does not): no raw-DOM hook, the composer wires KVision events.
    var sendChatAction: () -> Unit = {}
    val chatComposer = chatPanel.lapisChatComposer(onSend = { sendChatAction() })

    // --- V1.9.25 voting panel ("Abstimmen"), the third rail panel next to roster and chat -------------------------------------
    // The panel talks back through two sinks assigned right after `applyPanelVisibility` (a local function cannot be referenced before
    // its declaration). `leaving` is the "a leave is running" flag the receipt lock must not undo (the leave buttons disable themselves).
    var votingLockSink: (ConferenceVotingLock) -> Unit = {}
    var votingCloseSink: () -> Unit = {}
    var nudgeSink: suspend () -> Unit = {}
    var leaving = false
    val receiptLock = ConferenceReceiptLockApplier()
    val votingHandle =
        if (votingMember) {
            renderConferenceVotePanel(
                parent = videoArea,
                onLockChanged = { lock -> votingLockSink(lock) },
                onCloseRequested = { votingCloseSink() },
                onBoothExited = { voteController?.refreshNow() },
                operatorContext =
                    OperatorContext(
                        currentMemberId = localMemberId.orEmpty(),
                        isBoardOrAdmin = AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN),
                        canModerateRoom = canModerate,
                        roomMeetingId = { boundMeetingId },
                    ),
                sendNudge = { nudgeSink() },
                onStopStreamRequested = if (canModerate) ({ onStreamStopClicked() }) else null,
                onRefreshRoom = { voteController?.refreshNow() },
                loadRoomState = { fetchRoomVotingState(room.id) },
            )
        } else {
            null
        }
    streamStateSink = { status, reason -> votingHandle?.onStreamState(status, reason) }

    // --- Collapsible whiteboard side panel (V1.0 Wave 7 "Whiteboard", off by default) --------------
    // Same `vPanel`/`hide()`/toggle-button pattern as chatPanel above -- Kay/Tesler/Raskin: modeless,
    // coexisting, never a modal/grid-replacement -- see ConferenceWhiteboardPanel.kt class KDoc.
    val whiteboardPanel = callPanel.vPanel(spacing = 6) { addCssClasses("border rounded p-2") }
    whiteboardPanel.hide()
    var whiteboardOpen = false
    // Constructed once per connect (see the connect-success block below), NOT lazily on first open --
    // getWhiteboardState's own late-joiner seed is unconditional, see IConferenceWhiteboardService
    // .getWhiteboardState KDoc.
    var whiteboardController: ConferenceWhiteboardController? = null

    // --- Collapsible shared-notes side panel (V1.0 Wave 8 "Geteilte Notizen", off by default) -----
    // Same `vPanel`/`hide()`/toggle-button pattern as chatPanel/whiteboardPanel above -- see
    // ConferenceNotesController KDoc "Placement".
    val notesPanel = callPanel.vPanel(spacing = 6) { addCssClasses("border rounded p-2") }
    notesPanel.hide()
    // V1.9.184 -- the dock of the bar is the LAST child of the call panel (it was created above, in the middle, because the controls are
    // referenced all over this function): a sticky box rests on the bottom edge of the viewport only while nothing follows it in its parent.
    callPanel.remove(barDock)
    callPanel.add(barDock)
    var notesOpen = false
    // Constructed once per connect (mirrors whiteboardController's own "seed once per connect"
    // pattern) -- see IConferenceNotesService.getNotesState KDoc "late-joiner seed".
    var notesController: ConferenceNotesController? = null

    // V1.2.10 -- Badge statt `Button.text` (die Steuerleiste ist jetzt icon-only). `title`/
    // `aria-label` tragen weiterhin die vollständige, screenreader-taugliche Zählangabe; das
    // sichtbare `<span>`-Badge (siehe `chatBadgeEl`'s eigene `addAfterInsertHook`-Erzeugung oben)
    // trägt nur die nackte Zahl.
    fun updateChatToggleBadge() {
        val label = if (unreadChatCount > 0) gettext("Chat, %1 ungelesene Nachrichten", unreadChatCount) else tr("Chat")
        chatToggleButton.setDynamicA11yTitle(label)
        chatBadgeEl?.let { el ->
            if (unreadChatCount > 0) {
                el.textContent = unreadChatCount.toString()
                el.style.display = "flex"
            } else {
                el.style.display = "none"
            }
        }
    }

    // V1.2.9 Vollbildmodus, D7 -- analog updateChatToggleBadge; V1.2.10 auf Badge statt Text
    // umgestellt, siehe dessen Kommentar oben.
    fun updateRosterToggleBadge() {
        val label = if (tiles.isEmpty()) tr("Teilnehmende") else gettext("Teilnehmende, %1", tiles.size)
        rosterToggleButton.setDynamicA11yTitle(label)
        rosterBadgeEl?.let { el ->
            if (tiles.isNotEmpty()) {
                el.textContent = tiles.size.toString()
                el.style.display = "flex"
            } else {
                el.style.display = "none"
            }
        }
    }

    // --- V1.9.66 -- the bar never wraps: controls that do not fit move into the "Mehr" sheet (priority order in
    // `CONFERENCE_OVERFLOW_ORDER`), their labelled twins appear there. Started lazily by `applyPanelVisibility` (no hook), disconnected
    // in `cleanupFullscreen`. `barOverflowSink` is assigned once `applyMoreSummary` exists.
    var barOverflowSink: () -> Unit = {}
    val overflow =
        ConferenceControlsOverflow(
            bar = controlsRow,
            slots =
                buildList {
                    add(OverflowSlot(ConferenceControlSlot.SETTINGS, settingsButton, settingsTwin))
                    add(OverflowSlot(ConferenceControlSlot.MIC, micButton, micTwin))
                    add(OverflowSlot(ConferenceControlSlot.CAMERA, cameraButton, cameraTwin))
                    screenShareButton?.let { add(OverflowSlot(ConferenceControlSlot.SCREEN, it, screenTwin, mirrorPressed = true)) }
                    handControl?.let { add(OverflowSlot(ConferenceControlSlot.HAND, it.button, null)) }
                    add(OverflowSlot(ConferenceControlSlot.REACT, reactButton, reactTwin))
                    add(OverflowSlot(ConferenceControlSlot.ROSTER, rosterToggleButton, rosterTwin, mirrorPressed = true))
                    add(OverflowSlot(ConferenceControlSlot.CHAT, chatToggleButton, null))
                    votingToggle?.let { add(OverflowSlot(ConferenceControlSlot.VOTE, it.button, voteTwin, mirrorPressed = true)) }
                    meetingToggle?.let { add(OverflowSlot(ConferenceControlSlot.MEETING, it.button, meetingTwin, mirrorPressed = true)) }
                    add(OverflowSlot(ConferenceControlSlot.POLL, pollToggleButton, pollTwin, mirrorPressed = true))
                    add(OverflowSlot(ConferenceControlSlot.VIEW, viewButton, viewTwin))
                    moderation?.let {
                        add(OverflowSlot(ConferenceControlSlot.RECORD, it.recordButton, recordTwin))
                        add(OverflowSlot(ConferenceControlSlot.STREAM, it.streamButton, streamTwin))
                    }
                    add(OverflowSlot(ConferenceControlSlot.MORE, moreToggleButton, null))
                    backToMainButton?.let { add(OverflowSlot(ConferenceControlSlot.BACK, it, null)) }
                    exitGroup.endButton?.let { add(OverflowSlot(ConferenceControlSlot.END_FOR_ALL, it, endTwin)) }
                    add(OverflowSlot(ConferenceControlSlot.LEAVE, leaveButton, null))
                },
            dividers = listOf(divider2 to 2, divider3 to 3, divider4 to 4, divider5 to 5, divider6 to 6),
            onChanged = { barOverflowSink() },
            containerGroups = setOfNotNull(if (moderation != null) CONFERENCE_MODERATION_GROUP else null, CONFERENCE_EXIT_GROUP),
            reservedWidth = RoomControlBar.ZONE_SEPARATORS_RESERVED_PX,
        )
    moderation?.onStateChanged = {
        updateCaptureReasonLine()
        overflow.recompute()
        barOverflowSink()
    }

    /** The twins' section, the accessible name of "Mehr" and its state signs follow what moved into the sheet. */
    var lastMoreSummary = ""

    // Fullscreen rule inputs (set by `applyPanelVisibility`): "Mehr" is hidden in fullscreen only while nothing but the twins could be in
    // the sheet. Decided AFTER the overflow has been computed (and re-decided on every observer change), see `applyMoreVisibility`.
    var moreHideInFullscreenBase = false

    fun applyMoreVisibility() {
        val hide = moreHideInFullscreenBase && !streamSheetSection.visible && !barTwinSection.visible
        if (hide == !moreToggleButton.visible) return
        if (hide) moreToggleButton.hide() else moreToggleButton.show()
        // MORE counts in the width measurement only while shown: measure once more with the new state.
        overflow.recompute()
    }

    fun applyMoreSummary() {
        val moved = overflow.moved()
        if (moved.isEmpty()) barTwinSection.hide() else barTwinSection.show()
        val recordingInSheet = moderation?.recordingActive == true && ConferenceControlSlot.RECORD in moved
        val streamInSheet = moderation?.streamActive == true && ConferenceControlSlot.STREAM in moved
        val glyphs = conferenceMoreBadgeGlyphs(recordingInSheet, streamInSheet)
        if (glyphs != lastMoreSummary) {
            lastMoreSummary = glyphs
            moreBadge.content = glyphs
            if (glyphs.isEmpty()) {
                moreBadge.removeCssClass(ConferenceModerationGroup.BADGE_ON)
            } else {
                moreBadge.addCssClass(ConferenceModerationGroup.BADGE_ON)
            }
        }
        // `setStaticA11yLabel` writes on every call (it is re-applied by `applyPanelVisibility`, see there).
        moreToggleButton.setStaticA11yLabel(conferenceMoreButtonLabel(recordingInSheet, streamInSheet))
        applyMoreVisibility()
    }

    // --- V1.2.9 Vollbildmodus -- die EINE Rendering-Funktion, die aus panelState liest (Alan Kay:
    // ein Wertetyp, ein Reducer, eine reine Ableitung, Rendering ist dumm). Muss textuell NACH
    // rosterPanel/chatPanel/rosterToggleButton/chatToggleButton/fullscreenButton UND
    // updateChatToggleBadge/updateRosterToggleBadge stehen -- Kotlin erlaubt keine
    // Vorwärtsreferenz auf eine lokale Deklaration innerhalb desselben Funktionskörpers.
    fun applyPanelVisibility() {
        if (panelState.rosterVisible()) rosterPanel.show() else rosterPanel.hide()
        if (panelState.chatVisible()) {
            chatPanel.show()
            chatOpen = true
            unreadChatCount = 0
        } else {
            chatPanel.hide()
            chatOpen = false
        }
        updateChatToggleBadge()
        updateRosterToggleBadge()

        if (panelState.rosterVisible()) {
            rosterToggleButton.addCssClass("active")
        } else {
            rosterToggleButton.removeCssClass("active")
        }
        if (panelState.chatVisible()) {
            chatToggleButton.addCssClass("active")
        } else {
            chatToggleButton.removeCssClass("active")
        }
        // V1.2.10, Kare/Norman-Regel -- Ansichtsschalter (roster/chat/more/whiteboard/notes)
        // bekommen zusätzlich zu `title`/`aria-label` ein `aria-pressed`, das den Panel-Zustand
        // spiegelt; reine Handlungsknöpfe (mic/camera/screenShare/leave/backToMain) bekommen
        // KEINES -- sie lösen eine Aktion aus, sie halten keinen An/Aus-Zustand.
        rosterToggleButton.setAttributeIfChanged("aria-pressed", panelState.rosterVisible().toString())
        chatToggleButton.setAttributeIfChanged("aria-pressed", panelState.chatVisible().toString())

        val railLayout = conferenceRailLayout(panelState)
        if (railLayout.rosterCapped) {
            rosterPanel.addCssClass("lapis-conference-rail-capped")
        } else {
            rosterPanel.removeCssClass("lapis-conference-rail-capped")
        }
        if (railLayout.chatFlexible) {
            chatPanel.addCssClass("lapis-conference-rail-flexible")
        } else {
            chatPanel.removeCssClass("lapis-conference-rail-flexible")
        }

        // V1.9.25 -- the voting panel, its toggle (with the badge), its rail share and the receipt lock on the leave buttons.
        val votingOpen = panelState.votingVisible()
        votingHandle?.setOpen(votingOpen)
        val voteState = voteController?.state
        votingToggle?.update(
            openCount = voteState?.badgeCount() ?: 0,
            pressed = votingOpen,
            visible = votingOpen || (voteState?.bound ?: (boundMeetingId != null)),
        )
        meetingPaint()
        pollPaint()
        votingHandle?.panel?.let { panel ->
            panel.toggleCssClass("lapis-conference-rail-voting-major", railLayout.votingShare == ConferenceVotingRailShare.MAJOR_60)
            panel.toggleCssClass("lapis-conference-rail-voting-min", railLayout.votingShare == ConferenceVotingRailShare.MIN_40)
        }
        rosterPanel.toggleCssClass("lapis-conference-rail-capped-30", railLayout.rosterCap30)
        rosterPanel.toggleCssClass(
            "lapis-conference-rail-after-voting-major",
            railLayout.votingShare == ConferenceVotingRailShare.MAJOR_60 && panelState.rosterVisible(),
        )
        chatPanel.toggleCssClass(
            "lapis-conference-rail-after-voting-major",
            railLayout.votingShare == ConferenceVotingRailShare.MAJOR_60 && panelState.chatVisible(),
        )
        chatPanel.toggleCssClass("lapis-conference-rail-after-voting-min", railLayout.votingShare == ConferenceVotingRailShare.MIN_40)
        receiptLock.apply(
            locked = panelState.votingLock.blocksLeaving(),
            leaving = leaving,
            buttons = listOf(leaveButton, endButton, endTwin, backToMainButton),
        )

        // D6/Stolperfalle 7: KVision-Widgets kennen addCssClass/removeCssClass NUR auf sich selbst --
        // callPanel.getElement() liefert das rohe org.w3c.dom.HTMLElement, dort gilt classList.add/remove.
        // V1.9.108: the heading row is not painted in full screen -- a rename in progress is ended (back to the view state) BEFORE that,
        // otherwise the field would vanish together with the focus that sits in it.
        if (conferenceTitleReturnsToView(fullscreen = panelState.fullscreen, editing = titleEditing)) renderTitleViewMode()
        callPanel.getElement()?.classList?.let { classList ->
            if (panelState.fullscreen) classList.add("lapis-conference-fullscreen") else classList.remove("lapis-conference-fullscreen")
        }
        // V1.9.92: a rail panel opened or closed, full screen entered or left: the free width changed
        applyTileGrid()

        // V1.2.9, review fix -- CHANGELOG.md's own claim ("Whiteboard und geteilte Notizen sind im
        // Vollbild bewusst nicht verfügbar -- ihre Schalter werden dort ausgeblendet statt
        // deaktiviert") was previously undelivered: `whiteboardToggleButton`/`notesToggleButton`
        // sit in `controlsRow`, which is never gated by `.lapis-conference-config-row`, and this
        // function never touched them. Hiding just the switches would still leave an
        // ALREADY-OPEN panel visible/interactive across the transition -- "not available" must
        // also mean an open panel gets closed, not merely un-openable going forward.
        if (panelState.fullscreen) {
            whiteboardToggleButton?.hide()
            notesToggleButton?.hide()
            timerToggleButton?.hide()
            if (whiteboardOpen) {
                whiteboardOpen = false
                whiteboardPanel.hide()
            }
            if (notesOpen) {
                notesOpen = false
                notesPanel.hide()
            }
        } else {
            whiteboardToggleButton?.show()
            notesToggleButton?.show()
            timerToggleButton?.show()
        }
        whiteboardToggleButton?.setAttributeIfChanged("aria-pressed", whiteboardOpen.toString())
        notesToggleButton?.setAttributeIfChanged("aria-pressed", notesOpen.toString())

        // V1.2.10 -- "Mehr"-Blatt.
        if (panelState.moreOpen) moreSheet.show() else moreSheet.hide()
        if (panelState.moreOpen) moreToggleButton.addCssClass("active") else moreToggleButton.removeCssClass("active")
        moreToggleButton.setAttribute("aria-pressed", panelState.moreOpen.toString())
        // V1.9.184 -- the settings panel hangs on the gear; the gear says whether it is open (`aria-expanded`), and the panel is closed
        // on entering full screen (see `conferencePanelReduce`: the overlay bar fades there and an open panel would hang in the picture).
        if (panelState.settingsOpen) settingsSheet.show() else settingsSheet.hide()
        if (panelState.settingsOpen) settingsButton.addCssClass("active") else settingsButton.removeCssClass("active")
        settingsButton.setAttrIfChanged("aria-expanded", panelState.settingsOpen.toString())
        // Im Vollbild ist das Mehr-Blatt SONST inhaltsleer (alles darin ist bereits
        // `.lapis-conference-config-row`-ausgeblendet, siehe theme.css) -- Knopf entfernen statt ein
        // leeres Blatt anbietbar zu lassen (Jobs' Schlusswort, Design-Review V1.2.10).
        // V1.3.x Geräteauswahl -- Jobs' EIGENE Korrektur dieser Regel im Geräteauswahl-Review: die
        // Geräte-Gruppe trägt bewusst NICHT `.lapis-conference-config-row` (siehe `deviceGroup`
        // Deklaration oben) und überlebt den Vollbildmodus deshalb unverändert -- ein Teilnehmer darf
        // im Vollbild nie die Möglichkeit verlieren, Mikrofon/Kamera/Lautsprecher zu wechseln. Der
        // "Mehr"-Knopf bleibt im Vollbild daher sichtbar, SOLANGE die Geräte-Gruppe etwas anzuzeigen
        // hat -- kein Rückfall auf die alte "Vollbild = leerer Knopf weg"-Regel, kein versehentliches
        // Verstecken der einzigen im Vollbild noch erreichbaren Funktion.
        // V1.4.23 -- der Hintergrund-Abschnitt überlebt den Vollbildmodus ebenfalls (siehe
        // `backgroundSection`); im nicht unterstützten Fall zeigt er nur einen Erklärsatz, der den
        // Knopf im Vollbild nicht rechtfertigt.
        moreHideInFullscreenBase = panelState.fullscreen && !backgroundSection.supported
        backgroundSection.applyToggleAria()

        // V1.2.10 -- Auto-Hide-Sichtbarkeit der gesamten Steuerleiste (generell, nicht nur im
        // Vollbild -- iOS Safari hat keine Fullscreen-API, siehe `fullscreenApiAvailable`).
        // V1.9.184: the class goes on the bar AND on its dock -- the dock carries the surface, border and shadow, so hiding the bar alone
        // would leave an empty opaque strip (over the picture in full screen).
        if (panelState.controlsVisible) {
            controlsRow.removeCssClass("lapis-conference-controls-hidden")
            barDock.removeCssClass("lapis-conference-controls-hidden")
        } else {
            controlsRow.addCssClass("lapis-conference-controls-hidden")
            barDock.addCssClass("lapis-conference-controls-hidden")
        }

        val fullscreenLabel = if (panelState.fullscreen) tr("Vollbild beenden") else tr("Vollbild")
        fullscreenButton?.icon = if (panelState.fullscreen) "fas fa-compress" else "fas fa-expand"
        // title/aria-label MÜSSEN bei jedem Umschalten neu gesetzt werden -- addAfterInsertHook feuert
        // nur einmal beim initialen Insert, nicht bei jedem applyPanelVisibility()-Aufruf (Stolperfalle 8).
        // Bug fix (live user report, GitHub #1 follow-up) -- this used to write `fullscreenLabel`
        // straight into the DOM with no `resolvedA11yText()` strip (leaking `###KvI18nS###` into
        // the accessible name) and no `addAfterInsertHook` fallback for the very first call, before
        // this button's real element exists -- see [setStaticA11yLabel]'s own KDoc for the idiom.
        fullscreenButton?.setStaticA11yLabel(fullscreenLabel)

        // Bug fix (live user report, GitHub #1 follow-up) -- see the KDoc at this function's own
        // former one-time call site (now removed) for why these are re-applied on every call
        // instead of once at construction.
        screenShareButton?.setStaticA11yLabel(tr("Bildschirm teilen"))
        overflow.ensureObserving()
        overflow.recompute()
        applyMoreSummary()
        leaveButton.setStaticA11yLabel(if (isBreakout) tr("Besprechung ganz verlassen") else tr("Verlassen"))
        backToMainButton?.setStaticA11yLabel(tr("Zurück zum Hauptraum"))
        whiteboardToggleButton?.setStaticA11yLabel(tr("Whiteboard"))
        notesToggleButton?.setStaticA11yLabel(tr("Notizen"))

        // V1.4.19 -- der Baum wird von KVision asynchron gepatcht; nach dem Patch pausierte Videos
        // sofort (statt erst beim nächsten Watchdog-Tick) wieder anstossen.
        window.setTimeout({ callPanel.getElement()?.let { el -> resumeStalledVideos(el) } }, 0)
    }
    applyPanelVisibility() // initialer Render, Default-Zustand
    barOverflowSink = { applyMoreSummary() }

    // V1.9.25 -- the panel's two sinks, now that `applyPanelVisibility` exists.
    votingLockSink = { lock ->
        panelState = conferencePanelReduce(panelState, ConferencePanelEvent.VotingLockChanged(lock))
        applyPanelVisibility()
    }
    votingCloseSink = {
        if (panelState.votingVisible()) {
            panelState = conferencePanelReduce(panelState, ConferencePanelEvent.VotingToggled)
            applyPanelVisibility()
        }
    }
    // V1.9.25 -- the ballots of the room. Runs for everybody (a guest needs the status line); started once the call is connected, stopped
    // by every way out of the call (`ConferenceVoteRuntime.disposeActive`). The panel only ever hears about changes.
    voteController =
        ConferenceVotePollController(
            roomId = room.id,
            onUpdate = { update ->
                // V1.9.236 -- a moderator re-bound the room to another Sitzung (or removed the binding): the Sitzung panel asks again
                if (update.state.bound != voteBoundFromServer) meetingController?.refreshNow()
                voteBoundFromServer = update.state.bound
                updateVoteBindingHint()
                votingHandle?.apply(update)
                updateSecretBallotBanner()
                publishDock()
                guestVoteLine?.let { line ->
                    if (update.state.ballots.any { it.status == RoomBallotStatus.OPEN }) line.show() else line.hide()
                }
                var changed = update.listChanged
                if (votingHandle != null) {
                    update.newlyOpenedBallots.forEach { ballot ->
                        // the announcement always comes (also on a narrow screen, where the panel is NOT opened for the member)
                        votingHandle.announce(ballot.title)
                        panelState = conferencePanelReduce(panelState, ConferencePanelEvent.VotingAutoOpen(ballot.id))
                        changed = true
                    }
                }
                if (changed) applyPanelVisibility()
            },
            onFailure = { failed -> votingHandle?.applyFailure(failed) },
        )
    val narrowListener: (Event) -> Unit = {
        panelState = conferencePanelReduce(panelState, ConferencePanelEvent.ViewportChanged(narrowQuery.matches))
        applyPanelVisibility()
    }
    narrowQuery.addEventListener("change", narrowListener)
    // V1.9.236 -- the Sitzung panel. It is a panel of its own (not part of the roster/chat/vote reducer above): on a narrow screen it is a bottom
    // sheet like the others, so opening it closes the chat and the voting panel (unless a booth/receipt lock holds it), and opening one of them
    // closes it again (`yieldMeetingSheet`).
    var meetingState: ConferenceMeetingStateDto? = null
    val meetingHandle =
        if (votingMember) {
            renderConferenceMeetingPanel(
                parent = videoArea,
                roomId = room.id,
                onCloseRequested = { setMeetingPanelOpen(false) },
                onFreshState = { fresh ->
                    meetingState = fresh
                    meetingController?.adopt(fresh)
                    meetingPaint()
                },
                onStaleState = { meetingController?.refreshNow() },
                onOpenVotingPanel = { openVotingPanelFromMeeting() },
            )
        } else {
            null
        }
    meetingPaint = {
        meetingToggle?.update(visible = meetingState != null, pressed = meetingPanelOpen)
        meetingHandle?.setOpen(meetingPanelOpen && meetingState != null)
    }
    setMeetingPanelOpen = { open ->
        if (open != meetingPanelOpen) {
            if (open && (narrowQuery.matches || panelState.fullscreen)) {
                // a sheet on a sheet (or a second panel on the fullscreen rail) would hide one of them: the roster, the chat and the voting panel
                // make room (a booth/receipt lock is never overridden)
                if (panelState.rosterVisible()) panelState = conferencePanelReduce(panelState, ConferencePanelEvent.RosterToggled)
                if (panelState.chatVisible()) panelState = conferencePanelReduce(panelState, ConferencePanelEvent.ChatToggled)
                if (panelState.votingVisible() && panelState.votingLock == ConferenceVotingLock.NONE) {
                    panelState = conferencePanelReduce(panelState, ConferencePanelEvent.VotingToggled)
                }
            }
            // V1.9.304: the Sitzung sheet and the room-poll sheet share the edge too
            if (open && (narrowQuery.matches || panelState.fullscreen) && pollPanelOpen) setPollPanelOpen(false)
            meetingPanelOpen = open
            applyPanelVisibility()
            meetingController?.panelOpenChanged()
        }
    }
    meetingController =
        if (votingMember) {
            ConferenceMeetingPollController(
                roomId = room.id,
                fetch = { ConferenceMeetingRpc().getState(it) },
                isPanelOpen = { meetingPanelOpen },
                onUpdate = { state ->
                    meetingState = state
                    meetingHandle?.apply(state)
                    // the lead's panel opens itself once per room when the Sitzung is waiting to be opened (never on a narrow screen)
                    if (state != null &&
                        state.callerRole == MeetingSessionRole.LEAD &&
                        state.phase == MeetingSessionPhase.NOT_OPENED &&
                        !meetingPanelOpen &&
                        !narrowQuery.matches &&
                        ConferenceMeetingAutoOpen.claim(room.id)
                    ) {
                        setMeetingPanelOpen(true)
                    } else {
                        applyPanelVisibility()
                    }
                },
                onFailure = { failures -> meetingHandle?.applyFailure(failures) },
            )
        } else {
            null
        }
    meetingToggle?.button?.onClick {
        setMeetingPanelOpen(!meetingPanelOpen)
    }
    // V1.9.304 -- the room-poll panel: the same sheet discipline as the Sitzung panel (on a narrow screen or in fullscreen it takes the edge alone)
    val pollHandle =
        renderConferenceRoomPollPanel(
            parent = videoArea,
            roomId = room.id,
            onCloseRequested = { setPollPanelOpen(false) },
            onFreshState = { fresh -> pollController?.adopt(fresh) },
            onRefreshRequested = { pollController?.refreshNow() },
        )
    pollPaint = {
        val state = pollController?.state
        paintRoomPollToggle(button = pollToggleButton, state = state, pressed = pollPanelOpen)
        pollHandle.setOpen(pollPanelOpen && state != null)
        pollHandle.setStreaming(activeStreamDto != null)
    }
    setPollPanelOpen = { open ->
        if (open != pollPanelOpen) {
            if (open && (narrowQuery.matches || panelState.fullscreen)) {
                if (panelState.rosterVisible()) panelState = conferencePanelReduce(panelState, ConferencePanelEvent.RosterToggled)
                if (panelState.chatVisible()) panelState = conferencePanelReduce(panelState, ConferencePanelEvent.ChatToggled)
                if (panelState.votingVisible() && panelState.votingLock == ConferenceVotingLock.NONE) {
                    panelState = conferencePanelReduce(panelState, ConferencePanelEvent.VotingToggled)
                }
                if (meetingPanelOpen) setMeetingPanelOpen(false)
            }
            pollPanelOpen = open
            applyPanelVisibility()
            if (open) pollController?.refreshNow()
        }
    }
    pollController =
        ConferenceRoomPollController(
            roomId = room.id,
            onUpdate = { previous, next ->
                pollHandle.apply(next)
                // a new poll opens the panel by itself from 992 px on (never on a narrow screen), without moving the focus
                if (roomPollShouldAutoOpen(
                        previous,
                        next,
                        window.matchMedia(ROOM_POLL_WIDE_QUERY).matches,
                    )
                ) {
                    setPollPanelOpen(true)
                } else {
                    pollPaint()
                }
            },
            onFailure = { failures -> pollHandle.applyFailure(failures) },
        )
    pollToggleButton.onClick { setPollPanelOpen(!pollPanelOpen) }
    val voteRegistration =
        ConferenceVoteRuntime.register {
            voteController?.stop()
            pollController?.stop()
            pollHandle.dispose()
            meetingController?.stop()
            meetingHandle?.dispose?.invoke()
            votingHandle?.dispose?.invoke()
            narrowQuery.removeEventListener("change", narrowListener)
        }

    // V1.2.10 -- icon/`text-danger`-Zustand statt vormals `Button.text`-Umschaltung (die
    // Steuerleiste ist jetzt icon-only, siehe controlsRow-Deklaration oben). Deklariert hier, auf
    // Funktionsebene von `enterCall` (nicht innerhalb eines der beiden `AppScope.launch{}`-Blöcke,
    // die sie unten verwenden) -- Kotlin erlaubt keine Vorwärtsreferenz auf eine lokale Deklaration,
    // und dieselben Funktionen werden sowohl im initialen Connect-Block als auch in den späteren
    // `micButton.onClick`/`cameraButton.onClick`-Handlern gebraucht, die textuell NACH dem
    // Connect-Block stehen.
    // Bug fix (live user report, GitHub #1 follow-up -- "Buttons still have text, but only after
    // clicking them"): both functions below used a bare `getElement()?.let { ... }`, no fallback,
    // and no `resolvedA11yText()` strip. KVision's snabbdom patch cycle is asynchronous -- the very
    // first call, made synchronously right after the buttons are constructed (see below), ran
    // BEFORE the real `<button>` element existed in the DOM, so `getElement()` returned null and
    // the whole block silently no-op'd; nothing ever retried it, so `title`/`aria-label`/
    // `data-label` stayed unset until the NEXT call -- typically the click handler, by which point
    // the element obviously already exists, matching exactly what was reported: no under-icon text
    // on first render, text appears only after the first click. [setStaticA11yLabel] already
    // implements the correct idiom for this (its own KDoc: "`getElement() ?: addAfterInsertHook
    // { ... }`") -- despite its name/KDoc describing "a button whose accessible text NEVER changes
    // after construction", nothing about its body actually assumes that; each call independently
    // resolves and applies (or queues) the CURRENT label, so it works identically for a label that
    // changes on every call. Reused here rather than duplicated.
    fun updateMicButtonState() {
        // V1.9.108: while the moderators have locked the room's microphones for this person the button says so (lock symbol, label and
        // tooltip) instead of failing with a device error: the permission, not a data packet, is the truth.
        val view = conferenceMicButtonView(micEnabled = micEnabled, permitted = microphonePermitted)
        micButton.icon = view.iconCss
        if (view.danger) micButton.addCssClass("text-danger") else micButton.removeCssClass("text-danger")
        micButton.disabled = view.disabled
        micButton.setStaticA11yLabel(view.label)
        publishDock()
    }

    fun updateCameraButtonState() {
        cameraButton.icon = if (cameraEnabled) "fas fa-video" else "fas fa-video-slash"
        if (cameraEnabled) cameraButton.removeCssClass("text-danger") else cameraButton.addCssClass("text-danger")
        cameraButton.setStaticA11yLabel(if (cameraEnabled) tr("Kamera ausschalten") else tr("Kamera einschalten"))
        publishDock()
    }
    // Review fix (V1.2.10) -- `updateMicButtonState`/`updateCameraButtonState` were previously only
    // ever invoked from the initial connect block's failure branch (`!micOk`/`!cameraOk`) or from
    // the buttons' own `onClick` handlers, i.e. AFTER the participant's first click. In the ordinary
    // success path (permission granted, device works) neither function ever ran before that first
    // click, so `micButton`/`cameraButton` -- constructed icon-only with `text = ""` at declaration,
    // see `controlsRow`'s own KDoc -- carried no `title`/`aria-label`/`data-label` at all: no
    // accessible name for a screen-reader user, and no under-icon text on wide viewports, unlike
    // every other button in this row (roster/chat get theirs via `updateRosterToggleBadge`/
    // `updateChatToggleBadge` in `applyPanelVisibility()`'s own initial call; the rest via
    // `setStaticA11yLabel` at construction). Call both once here, synchronously, so the buttons carry
    // the correct labels for the `micEnabled = true` / `cameraEnabled = true` defaults (declared
    // above) from the very first render -- independent of whether the connect attempt below succeeds.
    updateMicButtonState()
    updateCameraButtonState()

    // V1.2.9, D5 -- Klick fordert nur an, `fullscreenchange` ist die alleinige Wahrheitsquelle. Beide
    // Listener sind Pflicht (Safari feuert nur `webkitfullscreenchange`, siehe Stolperfalle 10).
    val fullscreenChangeListener: (Event) -> Unit = {
        val el = callPanel.getElement()
        val isNowFullscreen = currentFullscreenElement() != null && currentFullscreenElement() == el
        panelState =
            conferencePanelReduce(
                current = panelState,
                event = if (isNowFullscreen) ConferencePanelEvent.FullscreenEntered else ConferencePanelEvent.FullscreenExited,
            )
        applyPanelVisibility()
    }
    document.addEventListener("fullscreenchange", fullscreenChangeListener)
    document.addEventListener("webkitfullscreenchange", fullscreenChangeListener)

    // V1.2.10 -- Auto-Hide der Steuerleiste, generell (nicht nur im Vollbild -- iOS Safari hat keine
    // Fullscreen-API, siehe `fullscreenApiAvailable`). Bewusste Abweichung vom Design-Review-Vorschlag
    // eines `window.setInterval`: dieses Modul hat bereits mehrere periodische Prüf-Schleifen
    // (`sweepGridReflow`/`pollInFlightRecordingStatus`/`pollInFlightStreamStatus`), alle als
    // `AppScope.launch { while (connectionState !is Ended) { delay(...); if (isLive()) ... } }` --
    // kein `setInterval`/`clearInterval`-Muster existiert irgendwo im Modul. Die Anforderung (ein
    // Reducer-Aufruf pro Sichtbarkeitswechsel, nicht pro Ereignis, throttled auf 1 Hz) wird im
    // etablierten Idiom umgesetzt -- macht ein explizites `clearInterval` beim Teardown überflüssig
    // (die Schleife endet von selbst, sobald `connectionState` [ConferenceConnectionState.Ended]
    // erreicht, exakt wie bei den drei anderen Sweeps -- NICHT sobald `isLive()` `false` wird, siehe
    // Bug-Fix-Kommentar bei `sweepGridReflow`: genau diese Verwechslung ließ alle vier Schleifen seit
    // Wave 6 nie auch nur einmal laufen). Der Handler selbst schreibt nur eine Variable (Atkinson):
    // kein Reducer-Aufruf bei jedem einzelnen `pointermove`, nur wenn die Leiste tatsächlich gerade
    // ausgeblendet war.
    var lastActivityMs = Clock.System.now().toEpochMilliseconds()
    val onControlsActivity: (Event) -> Unit = {
        lastActivityMs = Clock.System.now().toEpochMilliseconds()
        if (!panelState.controlsVisible) {
            panelState = conferencePanelReduce(panelState, ConferencePanelEvent.PointerActivity)
            applyPanelVisibility()
        }
    }
    document.addEventListener("pointermove", onControlsActivity)
    document.addEventListener("pointerdown", onControlsActivity)
    document.addEventListener("touchstart", onControlsActivity, js("({ passive: true })"))
    document.addEventListener("keydown", onControlsActivity)

    // Bug fix -- same Wave 6 regression `sweepGridReflow`'s own comment documents: launched here,
    // before the connect flow starts, `connectionState.isLive()` is `false` on the very first
    // check, so this V1.2.10 auto-hide sweep never ran either -- the control bar built earlier
    // this session never actually auto-hid in production. Outer guard restored to `!is Ended`.
    AppScope.launch {
        while (connectionState !is ConferenceConnectionState.Ended) {
            delay(CONFERENCE_CONTROLS_ACTIVITY_POLL_INTERVAL_MS)
            if (!connectionState.isLive()) continue
            if (panelState.controlsVisible &&
                Clock.System.now().toEpochMilliseconds() - lastActivityMs >= CONFERENCE_CONTROLS_AUTO_HIDE_MS
            ) {
                panelState = conferencePanelReduce(panelState, ConferencePanelEvent.InactivityElapsed)
                applyPanelVisibility()
            }
        }
    }

    // V1.2.9, D6 -- Pflicht-Aufräumen beim Verlassen des Calls (Resource-Leak- + "Lobby bleibt im
    // Browser-Vollbild"-Vermeidung). Muss textuell VOR der ersten returnToLobby(...)-Call-Site stehen.
    // V1.2.10 erweitert: räumt zusätzlich die vier Auto-Hide-Aktivitäts-Listener ab.
    fun cleanupFullscreen() {
        // V1.9.280: the in-room question and the moderator's count (timer, live region) end with the call, on every way out of it
        eventConsentDialog?.dispose()
        eventConsentDialog = null
        consentCount?.dispose()
        streamTargetsPanel.dispose()
        reactionPopover.dispose()
        handController?.dispose()
        timerController?.dispose()
        timerDialog?.close()
        document.removeEventListener("visibilitychange", timerVisibilityListener)
        // V1.9.25: the ballot poll, the receipt hook and the viewport listener end with the call, on every way out of it
        ConferenceVoteRuntime.disposeActive()
        noiseSuppressionController.dispose()
        devicePermissionRow.dispose()
        overflow.dispose()
        disposeTileGrid()
        viewPopover.dispose()
        stopViewBeat()
        document.removeEventListener("fullscreenchange", fullscreenChangeListener)
        document.removeEventListener("webkitfullscreenchange", fullscreenChangeListener)
        document.removeEventListener("pointermove", onControlsActivity)
        document.removeEventListener("pointerdown", onControlsActivity)
        document.removeEventListener("touchstart", onControlsActivity)
        document.removeEventListener("keydown", onControlsActivity)
        if (currentFullscreenElement() != null) {
            runCatching { exitBrowserFullscreen() }
        }
    }

    // V1.9.108: the moderation's one action of a roster row, in a FIXED slot (the row never jumps). The client cannot know whether another
    // person is BOARD/ADMIN (no role oracle): it shows the button and the server refuses uniformly.
    fun addRosterModerationSlot(
        row: Container,
        entry: ConferenceTileEntry,
        micState: ConferenceMicState,
    ) {
        if (!canModerate) return
        val action =
            conferenceModerationRowAction(
                canModerate = canModerate,
                targetId = entry.identity,
                localId = localMemberId,
                creatorId = room.createdByMemberId,
                targetPrivileged = null,
                callerPrivileged = AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN),
                micState = micState,
            )
        row.conferenceRosterActionSlot(action, entry.displayName) {
            AppScope.launch {
                if (action == ConferenceRosterAction.MUTE) {
                    guarded { rpcService<IConferenceModerationService>().muteParticipant(room.id, entry.identity) }
                } else {
                    val asked = guarded { rpcService<IConferenceModerationService>().requestUnmute(room.id, entry.identity) }
                    if (asked != null) notifySuccess(gettext("%1 wurde gebeten, das Mikrofon einzuschalten.", entry.displayName))
                }
            }
        }
    }

    fun refreshRoster() {
        rosterList.removeAll()
        if (tiles.isEmpty()) {
            rosterList.div(tr("Noch niemand verbunden.")) { addCssClasses("text-muted small") }
            return
        }
        tiles.values.sortedWith(compareBy({ !it.isLocal }, { it.displayName })).forEach { entry ->
            val row = rosterList.hPanel(spacing = 6) { addCssClasses("align-items-center flex-wrap") }
            // V1.0 Videokonferenzen, Wave 5, design review D11 -- badge BEFORE the name, matching
            // the one shipped call site (`App.kt`'s navbar: `guestBadge(...)` then the name). The
            // name div carries `flex-grow-1`, so a badge appended AFTER it would be flung to the
            // right edge next to "Moderator"/"Mikro an"/"Entfernen" -- visually detached from the
            // name it qualifies. No "(Gast)" text suffix here either -- the badge alone is the
            // marker in the roster (the navbar only adds text because its badge sits inside a
            // `.disabled` wrapper where the badge alone would read as decoration).
            guestHomeserverByIdentity[entry.identity]?.let { homeserverUrl -> row.guestBadge(homeserverUrl) }
            row.div(
                if (entry.isLocal) gettext("%1 (Sie)", entry.displayName) else entry.displayName,
            ) { addCssClasses("flex-grow-1 small") }
            // V1.9.85: the speaking symbol of the roster -- a decorative symbol (no text, `aria-hidden`), set from the mark state right
            // away and afterwards only toggled by `applySpeakingMarks` (a list rebuild per change would cost ~4 per second).
            // V1.9.127 -- the raised hand: the symbol AND the words, in the row of the person
            if (handController?.order?.contains(entry.identity) == true) {
                row.tag(TAG.I, className = "${ActionIcon.HAND.css} lapis-roster-hand") {
                    setAttribute("aria-hidden", "true")
                }
                row.span(tr("Hand gehoben"), className = "small lapis-roster-hand-text")
            }
            val markedNow = speakingMark.isMarked(entry.identity, Clock.System.now().toEpochMilliseconds())
            row.tag(TAG.I, className = "${ActionIcon.SPEAKING.css} lapis-roster-speaking") {
                setAttribute("aria-hidden", "true")
                display = if (markedNow) null else Display.NONE
                entry.rosterSpeakingMark = this
            }
            if (entry.identity == room.createdByMemberId) {
                row.statusBadge(tr("Moderator"), "primary")
            }
            // V1.9.108: Kare's symbol WITH its words ("Mikrofon an" / "Stumm" / "Von der Moderation stummgeschaltet"); the real mute state of
            // the person's track, not the old "does a track exist" guess. The person's own row also says when the room's lock is why.
            val micState = conferenceMicState(entry.hasMic, entry.micMuted, entry.mutedByModeration)
            row.conferenceMicStateIndicator(micState, lockedForMe = entry.isLocal && !microphonePermitted)
            addRosterModerationSlot(row, entry, micState)
            if (conferenceCanRemove(entry.identity, localMemberId, room.createdByMemberId, canModerate)) {
                val removeButton = row.actionButton(ActionIcon.REMOVE, tr("Entfernen"), style = ButtonStyle.OUTLINEDANGER)
                removeButton.addCssClass("btn-sm")
                removeButton.onClick {
                    removeParticipantConfirmDialog(entry.displayName) {
                        removeButton.disabled = true
                        AppScope.launch {
                            guarded { rpcService<IConferenceService>().removeParticipant(room.id, entry.identity) }
                            removeButton.disabled = false
                        }
                    }
                }
            }
            // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- manual override / mid-session
            // reassignment, moderator-only, only rendered while a batch is open. Design review
            // verdict #2 (must-fix): the select lists ONLY currently-open breakout rooms -- no
            // "Hauptraum" option, since IConferenceBreakoutService has no "move this one member back
            // to Main" method (only `assignParticipants`, which assigns TO a breakout room, and
            // `recallAll`, which recalls EVERYONE). Moving one specific person back to Main is
            // therefore not supported except via "Alle zurückholen" -- a stated V1 scope cut.
            if (canModerate && currentBreakoutRooms.isNotEmpty()) {
                val currentAssignmentId = currentBreakoutRooms.firstOrNull { entry.identity in it.assignedMemberIds }?.id
                val breakoutSelect =
                    row.select(options = untrustedOptions(currentBreakoutRooms.map { it.id to it.label }), value = currentAssignmentId)
                breakoutSelect.addCssClass("btn-sm")
                // A roster row is centred text; the KVision field wrapper's 16 px bottom margin would lift the select 8 px above it.
                breakoutSelect.addCssClass("mb-0")
                breakoutSelect.subscribe { selectedId ->
                    if (selectedId == null || selectedId == currentAssignmentId) return@subscribe
                    // The list's OWN index is reused verbatim as `breakoutIndex` -- see
                    // `currentBreakoutRooms`' own KDoc "stable meaning across the two RPCs".
                    val targetIndex = currentBreakoutRooms.indexOfFirst { it.id == selectedId }
                    if (targetIndex < 0) return@subscribe
                    AppScope.launch {
                        val result =
                            guarded {
                                rpcService<IConferenceBreakoutService>().assignParticipants(
                                    room.id,
                                    listOf(ConferenceBreakoutAssignmentInput(entry.identity, targetIndex)),
                                )
                            }
                        if (result != null) {
                            currentBreakoutRooms = result
                            updateBreakoutControlsVisibility()
                            refreshRosterRef()
                        }
                    }
                }
            }
        }
        muteAllControl?.update(
            conferenceMuteAllCandidates(
                micStates = tiles.mapValues { (_, e) -> conferenceMicState(e.hasMic, e.micMuted, e.mutedByModeration) },
                creatorId = room.createdByMemberId,
                localId = localMemberId,
            ),
        )
        updateRosterToggleBadge()
    }
    refreshRosterRef = ::refreshRoster

    fun setTileVideo(
        entry: ConferenceTileEntry,
        mediaElement: org.w3c.dom.HTMLMediaElement?,
    ) {
        // V1.9.71: a video that is on loan in the floating window comes home BEFORE the slot is cleared (otherwise it would stay there)
        ConferenceDock.videoLedger.reclaimSlot(entry.mediaSlot)
        clearElement(entry.mediaSlot)
        entry.hasCamera = mediaElement != null
        entry.video = mediaElement as? org.w3c.dom.HTMLVideoElement
        if (mediaElement != null) {
            mediaElement.style.cssText = "width:100%;height:100%;object-fit:cover;"
            // ELB-Test-Fix 2026-09-27 (Befund 6): a portrait stream (phone held upright) is letterboxed
            // inside the 16:9 tile instead of cropped -- `cover` on a 9:16 source in a 16:9 box keeps
            // only a narrow horizontal band and usually cuts the face off. The browser fires `resize`
            // on a <video> whenever the stream's intrinsic dimensions become known or change (phone
            // rotation, simulcast layer switch), `loadedmetadata` on first play -- both re-evaluate.
            (mediaElement as? org.w3c.dom.HTMLVideoElement)?.let { video ->
                val applyFit = {
                    video.style.setProperty("object-fit", conferenceVideoObjectFit(video.videoWidth, video.videoHeight))
                }
                video.addEventListener("loadedmetadata", { applyFit() })
                video.addEventListener("resize", { applyFit() })
                applyFit()
            }
            entry.mediaSlot.appendChild(mediaElement)
            entry.element.parentElement?.let { parent -> resumeStalledVideos(parent) }
        } else {
            // D4: camera off shows an avatar/initials placeholder, never a black rectangle -- this
            // distinction matters for a first-time user's trust in the tool (design review D4).
            entry.mediaSlot.textContent = conferenceInitials(entry.displayName)
        }
        ConferenceDock.notifyMediaChanged()
    }

    fun setTileMic(
        entry: ConferenceTileEntry,
        hasMic: Boolean,
    ) {
        entry.hasMic = hasMic
        // V1.9.108: a moderation mark never outlives the person's own unmute (the local tile switches here, remote ones on `TrackUnmuted`)
        if (hasMic && entry.isLocal) entry.mutedByModeration = false
        entry.micBadge.style.display = if (hasMic && !entry.micMuted) "none" else "block"
        refreshRoster()
    }

    // V1.9.108 -- the real mute state of ANOTHER person's microphone (`TrackMuted`/`TrackUnmuted`); an unmute also lifts the moderation mark.
    fun setRemoteMicMuted(
        entry: ConferenceTileEntry,
        muted: Boolean,
    ) {
        entry.micMuted = muted
        if (!muted) entry.mutedByModeration = false
        entry.micBadge.style.display = if (entry.hasMic && !muted) "none" else "block"
        refreshRoster()
    }

    // V1.9.85 -- sets the mark on one tile. Early return on no change; otherwise ONLY a class and a display value flip: no
    // `refreshRoster()`, no reordering, no change of aria-label or role.
    fun setTileSpeaking(
        entry: ConferenceTileEntry,
        on: Boolean,
    ) {
        if (entry.speaking == on) return
        entry.speaking = on
        toggleSpeakingMark(entry.element, entry.speakingBadge, on)
    }

    fun applySpeakingMarks(now: Long = Clock.System.now().toEpochMilliseconds()) {
        for (entry in tiles.values) {
            val marked = speakingMark.isMarked(entry.identity, now)
            setTileSpeaking(entry, marked)
            // the roster symbol is re-read from the entry every time: `refreshRoster` replaces the widget, never the entry
            entry.rosterSpeakingMark?.let { mark ->
                val wanted = if (marked) null else Display.NONE
                if (mark.display != wanted) mark.display = wanted
            }
        }
        // the floating window repaints only the marks (no ledger operation, no picture is moved)
        ConferenceFloatController.refreshSpeakingMarks()
    }

    fun stopSpeakingTick() {
        speakingTickHandle?.let { window.clearInterval(it) }
        speakingTickHandle = null
        stopViewBeat()
    }

    // V1.9.85 -- the beat of the mark. Deviation from the module's `AppScope.launch { while … delay }` sweeps: it must run ONLY while a
    // mark is shown ("the interval stops without an active mark"), hence an interval with a lossless teardown (every leave path calls
    // `stopSpeakingTick`; the beat also stops itself once the connection has ended).
    fun ensureSpeakingTick() {
        if (speakingTickHandle != null) return
        if (!speakingMark.hasActive(Clock.System.now().toEpochMilliseconds())) return
        speakingTickHandle =
            window.setInterval({
                val now = Clock.System.now().toEpochMilliseconds()
                if (connectionState is ConferenceConnectionState.Ended) {
                    speakingMark.clear()
                }
                speakingMark.touch(now)
                applySpeakingMarks(now)
                if (!speakingMark.hasActive(now)) stopSpeakingTick()
            }, CONFERENCE_SPEAKING_MARK_TICK_MS.toInt())
    }

    fun buildTile(
        identity: String,
        displayName: String,
        isLocal: Boolean,
    ): ConferenceTileEntry {
        val tile = document.createElement("div") as HTMLElement
        // ELB-Test-Fix 2026-09-27 (Befund 6, "Kacheln brechen ein, sobald ein Mobil-Teilnehmer beitritt"): the tile's size is
        // FIXED, never given by the intrinsic size of the <video> inside it (a portrait 9:16 phone stream would make its tile twice as
        // tall and `object-fit: cover` would then crop every landscape stream to a face-only band). Since V1.9.92 the fixed size is
        // the best-fit answer of `computeConferenceTileGrid`, written by `applyTileGrid` as the two variables `--lapis-tile-w` /
        // `--lapis-tile-h` on the priority zone (compact tiles get their own pixel size in `setTileZoneStyle`). See
        // `conferenceVideoObjectFit` for how a portrait stream is rendered inside the now-landscape tile.
        tile.style.cssText =
            "position:relative;background:var(--lapis-tile-bg);border:1px solid var(--lapis-tile-border);border-radius:6px;" +
            "overflow:hidden;flex:0 0 auto;width:var(--lapis-tile-w,100%);height:var(--lapis-tile-h,auto);" +
            "display:flex;align-items:center;justify-content:center;"

        val mediaSlot = document.createElement("div") as HTMLElement
        mediaSlot.style.cssText =
            "width:100%;height:100%;display:flex;align-items:center;justify-content:center;" +
            "color:var(--lapis-tile-text);font-size:28px;font-weight:600;"
        mediaSlot.textContent = conferenceInitials(displayName)
        tile.appendChild(mediaSlot)

        val nameBadge = document.createElement("div") as HTMLElement
        nameBadge.style.cssText =
            "position:absolute;left:6px;bottom:6px;background:rgba(0,0,0,0.55);color:var(--lapis-media-overlay-text);" +
            "font-size:12px;padding:2px 6px;border-radius:3px;max-width:var(--lapis-name-max,85%);overflow:hidden;" +
            "text-overflow:ellipsis;white-space:nowrap;"
        tile.appendChild(nameBadge)

        val micBadge = document.createElement("div") as HTMLElement
        micBadge.style.cssText =
            "position:absolute;right:6px;top:6px;background:rgba(0,0,0,0.55);color:var(--lapis-media-overlay-text);" +
            "font-size:11px;padding:2px 5px;border-radius:3px;display:none;"
        // V1.9.115: on a foreign tile the pin toggle owns the corner (44 px), the mute badge moves left of it
        if (!isLocal && !identity.endsWith("#screen")) micBadge.style.setProperty("right", "52px")
        // Same "###KvI18nS###" leak `resolvedA11yText`'s own KDoc documents (V1.2.10, title/aria-label
        // case) -- raw `.textContent` writes bypass KVision's tr() marker resolution just the same.
        micBadge.textContent = resolvedA11yText(tr("Stumm"))
        tile.appendChild(micBadge)

        // V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt", design review D12 -- top-left
        // pill: white text on rgba(0,0,0,0.55) (proven AA-4.5:1 combination the "Stumm" badge above
        // already ships, needed because the pill carries 11px TEXT) plus an 8px round dot filled
        // with `var(--lapis-guest-fill)` (3:1-class non-text signal on the always-dark tile). Colour
        // is never the sole signal -- the word "Gast" is always present (WCAG 1.4.1), same rule
        // StatusBadge.kt states app-wide. Hidden by default -- see `setTileGuest`.
        val guestBadgeEl = document.createElement("div") as HTMLElement
        guestBadgeEl.style.cssText =
            "position:absolute;left:6px;top:6px;background:rgba(0,0,0,0.55);color:var(--lapis-media-overlay-text);" +
            "font-size:11px;padding:2px 5px;border-radius:3px;display:none;" +
            "align-items:center;gap:4px;"
        val dot = document.createElement("span") as HTMLElement
        dot.style.cssText =
            "display:inline-block;width:8px;height:8px;border-radius:50%;background:${GuestBadgeColors.FILL};"
        guestBadgeEl.appendChild(dot)
        val guestLabel = document.createElement("span") as HTMLElement
        guestLabel.textContent = resolvedA11yText(tr("Gast"))
        guestBadgeEl.appendChild(guestLabel)
        tile.appendChild(guestBadgeEl)

        // V1.9.85 -- the active-speaker plaque, bottom right (top right = micBadge, top left = guest pill, bottom left = name). Symbol AND
        // the word, so the signal is never colour alone. `gettext`, not `tr()` (KvI18n marker in `textContent`, see micBadge above).
        // Purely decorative for assistive technology: no role, no live region, the tile's accessible name is untouched.
        val speakingBadge = createSpeakingBadge()
        tile.appendChild(speakingBadge)

        // Wave 4, D3: NO LONGER appends to `gridElement` here -- placement into the priority/compact
        // zone is [applyConferenceGridReflow]'s job now, called by [ensureTile] right after this
        // returns (see file KDoc "D3").
        // V1.9.127 -- the raised-hand badge (above the name, symbol AND words) and the reaction layer, built once, never moved.
        val handBadge = createHandBadge()
        tile.appendChild(handBadge)
        val reactionLayer = createReactionLayer()
        tile.appendChild(reactionLayer)
        val entry =
            ConferenceTileEntry(
                identity,
                displayName,
                isLocal,
                tile,
                mediaSlot,
                nameBadge,
                micBadge,
                guestBadgeEl,
                speakingBadge,
                reactionLayer,
                handBadge,
            )
        // V1.9.115 -- the pin toggle (top right, 44 x 44 px target; shown on hover / focus, always on a touch screen, see theme.css). The own
        // tile and a screen-share tile have none: nobody pins themselves, a shared screen is no person. The label is set with `setAttribute`
        // (never markup), the name is re-applied by `refreshPinButtons`.
        if (!isLocal && !identity.endsWith("#screen")) {
            val pin = document.createElement("button") as HTMLElement
            pin.setAttribute("type", "button")
            pin.className = "lapis-conference-pin"
            pin.setAttribute("aria-pressed", "false")
            pin.setAttribute("aria-label", gettext("%1 anheften", displayName))
            val glyph = document.createElement("i") as HTMLElement
            glyph.className = actionIconClasses(ActionIcon.PIN)
            glyph.setAttribute("aria-hidden", "true")
            pin.appendChild(glyph)
            pin.addEventListener("click", { event ->
                event.stopPropagation()
                pinHandler(identity)
            })
            tile.appendChild(pin)
            entry.pinButton = pin
        }
        return entry
    }

    /**
     * V1.0 Videokonferenzen, Wave 5, design review D12: set/updated from
     * `guestHomeserverByIdentity`, itself populated by `refreshGuestHomeservers` -- see that
     * function's own KDoc. `homeserverUrl == null` hides the pill (an ordinary member, or a guest
     * row not yet resolved).
     */
    fun setTileGuest(
        entry: ConferenceTileEntry,
        homeserverUrl: String?,
    ) {
        if (homeserverUrl != null) {
            entry.guestBadgeEl.style.display = "flex"
            entry.guestBadgeEl.title = guestBadgeAriaLabel(homeserverUrl)
            entry.guestBadgeEl.setAttribute("aria-label", guestBadgeAriaLabel(homeserverUrl))
        } else {
            entry.guestBadgeEl.style.display = "none"
        }
    }

    // Tile/roster label composition lives HERE, not baked into `displayName` at call sites -- every
    // caller passes the RAW `joinToken.displayName`/`RemoteParticipant.name`, never a pre-suffixed
    // string, so [ConferenceTileEntry.displayName] stays the single source of truth for
    // [conferenceInitials] and never accumulates a repeated "(Sie)" suffix (a real bug an earlier
    // version of this function had -- see the wave's own testing routine). Design review D12:
    // extracted into the pure, jsTest-covered `conferenceTileLabel` -- deliberately WITHOUT an
    // `isGuest` parameter, since guest status is now the dedicated `guestBadgeEl` pill above, never
    // a text suffix (see that field's own KDoc).
    fun tileLabel(entry: ConferenceTileEntry): String =
        conferenceTileLabel(
            displayName = entry.displayName,
            isLocal = entry.isLocal,
            isModerator = entry.identity == room.createdByMemberId,
        )

    fun ensureTile(
        identity: String,
        displayName: String,
        isLocal: Boolean = false,
    ): ConferenceTileEntry {
        tiles[identity]?.let { existing ->
            existing.displayName = displayName
            existing.nameBadge.textContent = tileLabel(existing)
            setTileGuest(existing, guestHomeserverByIdentity[identity])
            return existing
        }
        val entry = buildTile(identity, displayName, isLocal)
        entry.nameBadge.textContent = tileLabel(entry)
        setTileGuest(entry, guestHomeserverByIdentity[identity])
        tiles[identity] = entry
        if (identity.startsWith(GUEST_SHARE_IDENTITY_PREFIX)) guestShareChanged()
        handController?.let {
            toggleHandBadge(entry.handBadge, identity in it.order)
            entry.element.classList.toggle(CONFERENCE_TILE_HAND_CLASS, identity in it.order)
        }
        viewController.participantJoined(identity)
        refreshRoster()
        applyConferenceGridReflow()
        ConferenceDock.notifyMediaChanged()
        return entry
    }

    fun removeTile(identity: String) {
        val entry = tiles.remove(identity) ?: return
        if (identity.startsWith(GUEST_SHARE_IDENTITY_PREFIX)) guestShareChanged()
        speakingMark.forget(identity)
        viewController.participantLeft(identity)
        ConferenceDock.videoLedger.reclaimSlot(entry.mediaSlot)
        remoteCameraPublications.remove(identity)
        entry.element.parentNode?.removeChild(entry.element)
        refreshRoster()
        applyConferenceGridReflow()
        ConferenceDock.notifyMediaChanged()
    }

    /**
     * V1.0 Videokonferenzen, Wave 5 "Föderations-Gastbeitritt" -- deliberate new fetch (see
     * `guestHomeserverByIdentity`'s own KDoc). Called once right after LiveKit connect succeeds
     * (so an already-guest-populated roster is correct immediately, D4-style "the initial roster
     * must render instantaneously and completely") and again on `onParticipantJoined`, via
     * [scheduleGuestHomeserverRefresh]'s debounce -- a fresh joiner already triggers
     * `ensureTile`/`refreshRoster`, this just adds the roundtrip needed to learn whether they are a
     * guest. Deliberately NOT run on a timer -- unlike the recording/streaming polls, there is no
     * server-push signal for "a new guest's `oidc_guest_profile` became known", but each call does
     * fan out into an outbound LiveKit `ListParticipants` admin call (see
     * `ConferenceService.listParticipants`'s own body -- this KDoc previously, incorrectly, claimed
     * otherwise), which is exactly why [scheduleGuestHomeserverRefresh] exists: security-audit fix,
     * see that function's own KDoc "DoS amplification".
     */
    suspend fun refreshGuestHomeservers() {
        val participants = guarded { rpcService<IConferenceService>().listParticipants(room.id) } ?: return
        guestHomeserverByIdentity.clear()
        participants.forEach { p -> p.homeserverUrl?.let { url -> guestHomeserverByIdentity[p.memberId] = url } }
        tiles.values.forEach { entry -> setTileGuest(entry, guestHomeserverByIdentity[entry.identity]) }
        refreshRoster()
    }

    /**
     * Security-audit fix (DoS amplification): calling [refreshGuestHomeservers] directly from every
     * `onParticipantJoined` event meant filling a room to the participant cap cost on the order of
     * N² LiveKit admin round-trips concentrated in a short window (each connected client issuing its
     * own `listParticipants` RPC per join event), which could also exhaust the shared
     * `listRateLimiter` budget `getRoom`/`listActiveRooms` draw on too, making those fail with
     * `ConflictException` for a participant who did nothing wrong. This coalesces any burst of join
     * events within [GUEST_HOMESERVER_REFRESH_DEBOUNCE_MS] into a SINGLE trailing
     * [refreshGuestHomeservers] call: each new call cancels the still-pending previous one (if the
     * debounce window has not yet elapsed) before scheduling its own, so N joins in quick succession
     * still only ever produce ONE actual RPC once the roster settles down.
     */
    fun scheduleGuestHomeserverRefresh() {
        guestHomeserverRefreshJob?.cancel()
        guestHomeserverRefreshJob =
            AppScope.launch {
                delay(GUEST_HOMESERVER_REFRESH_DEBOUNCE_MS)
                refreshGuestHomeservers()
            }
    }

    fun showScreenShareStage(
        identity: String,
        displayName: String,
        track: Track,
    ) {
        // Wave 1 keeps only the most-recently-started share on stage -- multiple simultaneous shares
        // stacking/tabbing is out of scope (design review D4 "follow the standard convention, don't
        // invent a novel layout"). V1.9.115: the share is a TILE of its own, placed by the view logic like a camera (large in the
        // share view, a thumbnail in the strip, next to its owner in the gallery).
        shareTile?.let { old ->
            ConferenceDock.videoLedger.reclaimSlot(old.mediaSlot)
            old.element.parentNode?.removeChild(old.element)
        }
        // the sharer has a tile of their own in every normal case; make sure the layout knows the person even when the share arrives first
        ensureTile(identity, displayName)
        val entry = buildTile("$identity#screen", displayName, isLocal = false)
        val mediaElement = track.attach()
        mediaElement.className = "lapis-conference-share-media"
        mediaElement.style.cssText = "width:100%;height:100%;max-height:none;object-fit:contain;"
        clearElement(entry.mediaSlot)
        entry.mediaSlot.appendChild(mediaElement)
        activeScreenShareVideo = mediaElement as? org.w3c.dom.HTMLVideoElement
        activeScreenShareLabel = gettext("Bildschirm von %1", displayName)
        entry.nameBadge.textContent = gettext("%1 teilt den Bildschirm", displayName)
        entry.video = activeScreenShareVideo
        shareTile = entry
        activeScreenShare = identity to track
        if (identity.startsWith(GUEST_SHARE_IDENTITY_PREFIX)) guestShareChanged()
        viewController.shareStarted(identity)
        applyConferenceGridReflow()
        resumeStalledVideos(entry.element.parentElement ?: entry.element)
        ConferenceDock.notifyMediaChanged()
    }

    fun hideScreenShareStageIfCurrent(
        identity: String,
        track: Track,
    ) {
        val current = activeScreenShare ?: return
        if (current.first != identity) return
        track.detach().forEach { el -> el.parentNode?.removeChild(el) }
        shareTile?.let {
            ConferenceDock.videoLedger.reclaimSlot(it.mediaSlot)
            it.element.parentNode?.removeChild(it.element)
        }
        shareTile = null
        activeScreenShare = null
        activeScreenShareVideo = null
        if (identity.startsWith(GUEST_SHARE_IDENTITY_PREFIX)) guestShareChanged()
        viewController.shareEnded()
        applyConferenceGridReflow()
        ConferenceDock.notifyMediaChanged()
    }

    fun appendChatLine(
        sender: String,
        text: String,
        isOwn: Boolean,
    ) {
        chatLog.div(gettext("%1: %2", sender, text)) {
            if (isOwn) addCssClasses("fw-bold text-end")
        }
        chatLog.getElement()?.let { el -> el.scrollTop = el.scrollHeight.toDouble() }
        if (!chatOpen && !isOwn) {
            unreadChatCount += 1
            updateChatToggleBadge()
        }
    }

    // Wave 4, D10 -- the ONE place `connectionState` is ever mutated, and the function that makes it
    // an ACTUALLY UI-driving state machine, not just an internal label: disables the local
    // media/chat controls while not `Connected`, and shows a calm, non-alarming status line while
    // `Connecting`/`Reconnecting` (never danger-red -- LiveKit is actively retrying, matching this
    // file's own established "don't falsely alarm" tone, see `pauseStreamConfirmDialog`'s copy).
    fun renderConnectionState() {
        when (connectionState) {
            is ConferenceConnectionState.Connecting -> {
                connectionStatusLine.content = tr("Verbindung wird hergestellt …")
                connectionStatusLine.show()
            }
            is ConferenceConnectionState.Reconnecting -> {
                connectionStatusLine.content = tr("Verbindung unterbrochen -- wird automatisch neu verbunden …")
                connectionStatusLine.show()
            }
            // V1.0 Videokonferenzen, Wave 6 -- design review, locked copy. Deliberately noncommittal
            // (must not claim "Sie werden verschoben" before the resolution RPC confirms that -- it
            // might just as easily resolve to Ended) and deliberately distinct from both the
            // `Connecting`/`Reconnecting` copy above, so the sequence a participant actually sees
            // ("Verbindung wird geprüft …" -> brief gap while this old invocation is abandoned ->
            // "Verbindung wird hergestellt …" of the fresh session) reads as one continuous,
            // intentional room change, not a crash. Same calm, non-alarming tone as the other two
            // in-progress states -- never danger-red.
            is ConferenceConnectionState.Resolving -> {
                connectionStatusLine.content = tr("Verbindung wird geprüft …")
                connectionStatusLine.show()
            }
            is ConferenceConnectionState.Connected,
            is ConferenceConnectionState.Failed,
            is ConferenceConnectionState.Ended,
            is ConferenceConnectionState.Disconnected,
            -> connectionStatusLine.hide()
        }
        val interactive = connectionState is ConferenceConnectionState.Connected
        micButton.disabled = !interactive
        cameraButton.disabled = !interactive
        screenShareButton?.disabled = !interactive
        chatComposer.sendButton.disabled = !interactive
        overflow.recompute()
    }

    /** See [conferenceConnectionReduce] KDoc -- unlisted (state, event) pairs are ignored, never
     * thrown, so a duplicate/out-of-order LiveKit push can never crash this screen. */
    fun transition(event: ConferenceConnectionEvent) {
        connectionState = conferenceConnectionReduce(connectionState, event)
        ConferenceCallPresence.set(live = connectionState.countsAsLiveCall())
        // V1.9.70: the dock mirrors the connection (the mini bar shows "connecting", "running", "switching")
        if (ConferenceDock.isCurrent(dockGeneration) && ConferenceDock.isCurrentInstance(dockInstance)) {
            when (connectionState) {
                is ConferenceConnectionState.Connected -> ConferenceDock.dispatch(DockEvent.Connected(dockSnapshot()))
                is ConferenceConnectionState.Resolving -> ConferenceDock.dispatch(DockEvent.DisconnectResolving)
                else -> publishDock()
            }
        }
        renderConnectionState()
        // V1.9.25: no ballot polling once the call is over (the server would only deny it)
        if (connectionState is ConferenceConnectionState.Ended) voteRegistration.dispose()
    }

    // V1.3.x Geräteauswahl -- `session` muss bereits DEKLARIERT sein (Kotlin erlaubt in lokalen
    // Funktionskörpern keine Vorwärtsreferenz auf eine später deklarierte lokale Variable, exakt
    // dieselbe Regel wie bei der Geräte-Gruppe weiter oben), bevor `refreshDeviceOptions`/
    // `applyActiveDeviceToSelect` unten sie referenzieren können -- deshalb `lateinit var session`
    // hier VORGEZOGEN, die eigentliche Zuweisung (`session = LiveKitRoomSession(...)`) bleibt weiter
    // unten, NACH beiden Funktionen, deren Konstruktor-Callbacks (`onActiveDeviceChanged`/
    // `onMediaDevicesChanged`) sie referenzieren. `session` ist an dieser Stelle nur DEKLARIERT, noch
    // nicht zugewiesen -- unproblematisch, da beide Funktionskörper `session` erst bei tatsächlichem
    // AUFRUF lesen, nicht bei ihrer eigenen Deklaration.
    lateinit var session: LiveKitRoomSession
    noiseChainProvider = { runCatching { session.noiseSuppressionChain() }.getOrNull() }

    suspend fun refreshDeviceOptions(preserveFocusedSelect: Boolean = false) {
        // Doppelt dient als (a) einfache Mutex-Sperre gegen zwei überlappende Enumerationsläufe UND
        // (b) das in Abschnitt 10 (Stolperfalle 7 in der Sache, hier vereinfacht) besprochene
        // Zurückstellen, solange der Nutzer gerade eines der drei Dropdowns fokussiert hat. Bewusst
        // OHNE Blur-Listener-basiertes Nachholen (siehe Plan Abschnitt 9 "DoS/Robustheit" -- dort als
        // Review-Empfehlung, nicht als Pflicht-Scope eingestuft): ein während einer Fokussierung
        // verpasster Hotplug-Event wird beim NÄCHSTEN `MediaDevicesChanged` nachgeholt, statt einen
        // zusätzlichen Listener-Lebenszyklus verwalten zu müssen.
        if (deviceRefreshGate.shouldDefer(preserveFocusedSelect)) return
        val kindsAndSelects =
            buildList {
                add(ConferenceDeviceKind.MICROPHONE to micDeviceSelect)
                add(ConferenceDeviceKind.CAMERA to cameraDeviceSelect)
                speakerDeviceSelect?.let { add(ConferenceDeviceKind.SPEAKER to it) }
            }
        if (preserveFocusedSelect) {
            val focusedEl = document.activeElement
            // `Select` ist ein KVision-Wrapper um Label + das eigentliche `<select>` (`Select.input`,
            // eine `SelectInput`) -- `document.activeElement` zeigt auf das native `<select>`-Element,
            // NICHT auf `Select.getElement()`s umschließendes `<div>` (Plan Stolperfalle 5).
            val hasFocus = kindsAndSelects.any { (_, select) -> select.input.getElement() == focusedEl }
            if (hasFocus) return
        }
        deviceRefreshGate.start()
        try {
            var micPermissionState = DevicePermissionState.GRANTED
            var cameraPermissionState = DevicePermissionState.GRANTED
            kindsAndSelects.forEach { (kind, select) ->
                val enumeration = guarded { session.listDevicesWithRawCount(kind) } ?: DeviceEnumeration(emptyList(), 0)
                val options = enumeration.usable
                // V1.9.169 -- permission state of this kind (the speaker follows the microphone). A session that publishes nothing never
                // shows the block; there the group stays hidden as before.
                val permissionState =
                    when {
                        !session.publishesMedia -> DevicePermissionState.GRANTED
                        kind == ConferenceDeviceKind.SPEAKER -> micPermissionState
                        else ->
                            conferenceDevicePermissionState(
                                devicePermissionProvider.query(kind),
                                RawEnumeration(enumeration.rawCount, options.size),
                            )
                    }
                if (kind == ConferenceDeviceKind.MICROPHONE) micPermissionState = permissionState
                if (kind == ConferenceDeviceKind.CAMERA) cameraPermissionState = permissionState
                if (conferenceDeviceRowMode(permissionState, options.size) == DeviceRowMode.PLACEHOLDER) {
                    // Nothing is read, written or removed in the persisted preference here: the stored id is still valid, only not listed yet.
                    applyDevicePlaceholder(select, tr("Erst nach Freigabe verfügbar")) { applyingProgrammaticDeviceValue = it }
                    return@forEach
                }
                clearDevicePlaceholder(select)
                val storageKey = conferenceDeviceStorageKey(kind)
                val rawStored = localStorage[storageKey]
                val stored = conferenceStoredDeviceId(rawStored)
                // V1.4.19 -- ein früher persistierter leerer/blanker Wert (Erst-Beitritt ohne
                // Kamera-/Mikrofonfreigabe liefert `deviceId == ""`) wird verworfen und entfernt, nie an
                // LiveKit weitergereicht (`exact: ""` -> OverconstrainedError).
                if (rawStored != null && stored == null) {
                    try {
                        localStorage.removeItem(storageKey)
                    } catch (e: Throwable) {
                        // Storage gesperrt -- ohne Persistenz weiterlaufen.
                    }
                }
                val active = conferenceUsableDeviceId(session.activeDeviceId(kind))
                val availableDeviceIds = options.map { it.deviceId }
                val preferred = conferencePreferredDeviceId(stored, active, availableDeviceIds)
                // Hotplug-Fall (nicht die allererste Enumeration nach dem Beitritt): das bisher
                // aktive Gerät ist aus der OS-Liste verschwunden -- rein informativ, siehe
                // `conferenceDeviceLostMessage` KDoc. Review fix -- nur zeigen, wenn `preferred`
                // tatsächlich ein Ersatzgerät gefunden hat, siehe `conferenceShouldNotifyDeviceLost`
                // KDoc.
                if (conferenceShouldNotifyDeviceLost(preserveFocusedSelect, active, availableDeviceIds, preferred)) {
                    notifyInfo(conferenceDeviceLostMessage(kind))
                }
                // SECURITY: nur `option.rawLabel` fließt in die UI-Beschriftung, NIEMALS in
                // `localStorage`/Logs/RPCs -- nur `deviceId` wird unten persistiert.
                // ELB-Test-Fix 2026-09-27 (Befund 2): a persisted preference that LiveKit is NOT yet
                // using is applied for real, not merely displayed -- see conferenceStoredDeviceToApply
                // KDoc for the bug this closes. Failure is silent (console only, no toast: the user did
                // not act, this is a restore) and falls back to showing LiveKit's actual active device,
                // so the dropdown never claims a device that is not in use.
                val toApply = conferenceStoredDeviceToApply(stored, active, availableDeviceIds)
                val shown =
                    if (toApply == null) {
                        preferred
                    } else {
                        // `runCatching`, NOT `guarded {}`: `switchDevice` signals success with `null`, and
                        // `guarded {}` also yields `null` for a thrown exception -- the same collision
                        // `LiveKitRoomSession.setCamera`'s KDoc documents. A throw here is a failure.
                        val failure =
                            runCatching { session.switchDevice(kind, toApply) }
                                .getOrElse { ConferenceDeviceFailure.OTHER }
                        if (failure == null) {
                            toApply
                        } else {
                            kotlin.js.console.warn(
                                "Stored ${kind.jsKind} preference could not be applied ($failure); showing the active device",
                            )
                            conferenceUsableDeviceId(session.activeDeviceId(kind))
                        }
                    }
                applyingProgrammaticDeviceValue = true
                select.options =
                    options.mapIndexed { index, option ->
                        option.deviceId to conferenceDeviceOptionLabel(kind, option.rawLabel, index + 1)
                    }
                select.value = shown
                applyingProgrammaticDeviceValue = false
                if (options.isEmpty()) {
                    select.hide()
                } else {
                    select.show()
                }
            }
            devicePermissionRow.render(micPermissionState, cameraPermissionState)
            // V1.9.184: the device block hangs on the gear now, so it no longer decides whether "Mehr" is shown in full screen.
            applyPanelVisibility()
        } finally {
            if (deviceRefreshGate.finish()) AppScope.launch { refreshDeviceOptions() }
        }
    }
    refreshForPermission = { refreshDeviceOptions() }
    focusMicSelectForPermission = {
        micDeviceSelect.input
            .getElement()
            ?.unsafeCast<HTMLElement>()
            ?.focus()
    }

    /** Reiner UI-Sync, ausgelöst von [LiveKitRoomSession]'s `onActiveDeviceChanged` -- NIEMALS
     * `localStorage` schreiben hier (Teslers Ruling: nur ein NUTZERGETRIEBENER, erfolgreicher
     * Dropdown-Wechsel persistiert, siehe `select.subscribe {}` unten). */
    fun applyActiveDeviceToSelect(
        kind: ConferenceDeviceKind,
        deviceId: String,
    ) {
        // V1.9.120: the tones leave through the speaker the person chose (best effort)
        if (kind == ConferenceDeviceKind.SPEAKER) joinLeaveSoundPlayer.setSink(conferenceUsableDeviceId(deviceId))
        val select =
            when (kind) {
                ConferenceDeviceKind.MICROPHONE -> micDeviceSelect
                ConferenceDeviceKind.CAMERA -> cameraDeviceSelect
                ConferenceDeviceKind.SPEAKER -> speakerDeviceSelect
            } ?: return
        // V1.4.19 -- ein blanker Wert ist nie eine gültige Auswahl.
        val usableDeviceId = conferenceUsableDeviceId(deviceId) ?: return
        if (select.value == usableDeviceId) return
        applyingProgrammaticDeviceValue = true
        select.value = usableDeviceId
        applyingProgrammaticDeviceValue = false
    }

    // V1.4.23 Videokonferenz-Hintergrundeffekte -- Controller (Anwendung auf den lokalen Kamera-Track,
    // Fehlerpfad, Persistenz) und der zuletzt bekannte LIVE-Kamera-Track. `localCameraTrack` ist `null`,
    // solange die Kamera aus ist (`onLocalVideoTrack(null)`): ein Klick speichert dann nur die Absicht,
    // angewendet wird mit dem nächsten Track. Nach jedem `setProcessor`/`stopProcessor` wird
    // `resumeStalledVideos` angestoßen (ein `srcObject`-Tausch pausiert `<video>`, V1.4.19).
    var localCameraTrack: LocalVideoTrack? = null
    // V1.9.129 "Video-Overlays" -- the drawing step of the camera pipeline. Only built where overlays are offered AND this browser can run
    // the processor; `overlayController` (below the background controller, which it hands its scene to) is reached through a pointer.
    var overlayController: ConferenceVideoOverlayController? = null
    val overlayCompositor =
        if (overlaySection.supported) {
            VideoOverlayCompositor(
                loader = BrowserOverlayBitmapLoader(),
                surface = CanvasOverlaySurface(),
                onDrawFailure = { overlayController?.onDrawFailure() },
                onFrameSizeMismatch = { width, height -> overlayController?.onFrameSizeMismatch(width, height) },
            )
        } else {
            null
        }
    // V1.9.142 "Kamera-Filter" -- the frame stage (light, colour, skin smoothing). Only built where the panel is offered AND this browser can run it.
    var cameraFilterController: ConferenceCameraFilterController? = null
    val cameraFilterStage: CameraFilterStage? =
        if (cameraFilterSection.supported) {
            WebGlCameraFilterStage(
                onFailure = { cameraFilterController?.onStageFailure() },
                onPerfAction = { action -> cameraFilterController?.onPerfAction(action) },
                onSmoothingUnavailable = { cameraFilterController?.onSmoothingUnavailable() },
            )
        } else {
            null
        }
    val backgroundController =
        ConferenceBackgroundController(
            notifyFailure = ::notifyError,
            onProcessedStreamSwapped = {
                callPanel.getElement()?.let { el -> resumeStalledVideos(el) }
                runCatching { overlaySection.refreshPreview() }
                runCatching { cameraFilterSection.refreshPreview() }
            },
            // Audit-Befund N7: `render(...)` ist DOM-Arbeit ausserhalb des controller-eigenen try/catch --
            // ein einzelner Renderfehler darf nie den Anwendungs-/Fehlerpfad des Controllers abbrechen
            // (dieselbe Klammer wie in `disposeBackgroundEffects`).
            onStateChanged = { state -> runCatching { backgroundSection.render(state) } },
            supported = backgroundAvailability == ConferenceBackgroundAvailability.AVAILABLE,
            overlayPort =
                if (overlayCompositor != null || cameraFilterStage != null) {
                    CompositorOverlayPort(overlayCompositor, cameraFilterStage)
                } else {
                    null
                },
            // The processor failed: each side that wanted it is told (a side that wanted nothing must not report a failure of its own).
            onOverlayFailure = { failure ->
                if (overlayCompositor?.hasScene == true) overlayController?.onProcessorFailure(failure)
                if (cameraFilterStage?.active == true) cameraFilterController?.onProcessorFailure()
            },
        )
    backgroundController.restoreDesiredFromStorage()

    // The own tile says, as long as overlays are drawn OR a camera filter changes the picture, that this is what OTHERS see (Tesler: no invisible mode).
    fun setOverlaySelfNote(on: Boolean) {
        val tile = tiles[joinToken.identity]?.element ?: return
        var note = tile.querySelector(".lapis-conference-overlay-self-note") as? HTMLElement
        if (note == null) {
            if (!on) return
            note = document.createElement("span") as HTMLElement
            note.className = "lapis-conference-overlay-self-note"
            note.setAttribute("aria-hidden", "true")
            note.textContent = gettext("So sehen andere Sie")
            tile.appendChild(note)
        }
        note.style.display = if (on) "inline-flex" else "none"
    }
    var overlayDrawingNow = false
    var cameraFilterActiveNow = false
    if (overlayCompositor != null) {
        overlayController =
            ConferenceVideoOverlayController(
                offered = joinToken.videoOverlaysOffered,
                availability = backgroundAvailability,
                displayName = joinToken.displayName,
                compositor = overlayCompositor,
                backgroundController = backgroundController,
                currentTrack = { localCameraTrack?.let(::LiveKitBackgroundTrack) },
                frameSize = {
                    runCatching {
                        val settings = localCameraTrack.asDynamic().mediaStreamTrack.getSettings()
                        (settings.width as Number).toInt() to (settings.height as Number).toInt()
                    }.getOrNull()
                },
                loadLibrary = { loadVideoOverlayLibrary() },
                notifyFailure = ::notifyError,
                onChanged = { ui ->
                    runCatching { overlaySection.render(ui) }
                    overlayDrawingNow = ui.drawing
                    runCatching { setOverlaySelfNote(overlayDrawingNow || cameraFilterActiveNow) }
                },
            )
        onOverlayChange = { settings -> AppScope.launch { runCatching { overlayController.update(settings) } } }
        overlayPreviewBridge.delegate =
            object : OverlayPreviewHost {
                override fun cameraOn(): Boolean = localCameraTrack != null

                override fun attachPreview(video: HTMLVideoElement): Boolean =
                    localCameraTrack?.let { track ->
                        runCatching { track.attach(video) }.isSuccess
                    } ?: false

                override fun detachPreview(video: HTMLVideoElement) {
                    runCatching { localCameraTrack?.detach(video) }
                }

                override fun drawStaticScene(canvas: HTMLCanvasElement) {
                    AppScope.launch {
                        runCatching {
                            overlayController.withPreviewScene { prepared -> drawPreparedSceneOnto(canvas.getContext("2d"), prepared) }
                        }
                    }
                }
            }
        AppScope.launch { runCatching { overlayController.start() } }
    }
    if (cameraFilterStage != null) {
        val filterController =
            ConferenceCameraFilterController(
                offered = cameraFilterSection.offered,
                availability = backgroundAvailability,
                stage = cameraFilterStage,
                backgroundController = backgroundController,
                currentTrack = { localCameraTrack?.let(::LiveKitBackgroundTrack) },
                notifyFailure = ::notifyError,
                onChanged = { ui ->
                    runCatching { cameraFilterSection.render(ui) }
                    cameraFilterActiveNow = ui.filtering
                    runCatching { setOverlaySelfNote(overlayDrawingNow || cameraFilterActiveNow) }
                },
            )
        cameraFilterController = filterController
        onCameraFilterSlider = { change -> AppScope.launch { runCatching { filterController.onSliderMoved(change) } } }
        onCameraFilterToggle = { on -> AppScope.launch { runCatching { filterController.setEnabled(on) } } }
        onCameraFilterReset = {
            AppScope.launch {
                runCatching { filterController.resetAll() }
                runCatching { cameraFilterSection.focusMainSwitch() }
            }
        }
        onCameraFilterRetry = { AppScope.launch { runCatching { filterController.retrySmoothing() } } }
        cameraFilterPreviewBridge.delegate =
            object : OverlayPreviewHost {
                override fun cameraOn(): Boolean = localCameraTrack != null

                override fun attachPreview(video: HTMLVideoElement): Boolean =
                    localCameraTrack?.let { track ->
                        runCatching { track.attach(video) }.isSuccess
                    } ?: false

                override fun detachPreview(video: HTMLVideoElement) {
                    runCatching { localCameraTrack?.detach(video) }
                }

                override fun drawStaticScene(canvas: HTMLCanvasElement) = Unit
            }
        AppScope.launch { runCatching { filterController.start() } }
    }
    onBackgroundSelect = { choice ->
        AppScope.launch {
            runCatching { backgroundController.select(choice, localCameraTrack?.let(::LiveKitBackgroundTrack)) }
        }
    }

    // V1.9.4 -- lädt die eigenen Bilder EINMAL pro Beitritt (nur wenn der Abschnitt überhaupt
    // unterstützt wird) und gleicht die gespeicherte Absicht mit der tatsächlichen Liste ab
    // (Stolperfalle S3: ein inzwischen auf einem anderen Gerät gelöschtes Bild darf beim Beitritt
    // nicht als LOAD_FAILED aufschlagen).
    suspend fun loadAndReconcileCustomBackgrounds() {
        if (backgroundAvailability != ConferenceBackgroundAvailability.AVAILABLE) return
        val list = runCatching { rpcService<IConferenceBackgroundService>().listMine() }.getOrNull()
        list?.let { backgroundSection.setCustomImages(it) }
        runCatching {
            backgroundController.reconcileCustomImages(
                ids = list?.map { it.id }?.toSet(),
                track = localCameraTrack?.let(::LiveKitBackgroundTrack),
            )
        }
    }
    AppScope.launch { loadAndReconcileCustomBackgrounds() }

    onBackgroundUploadFile = { file ->
        AppScope.launch {
            backgroundSection.setUploadInProgress(true)
            backgroundSection.showStatus(null)
            // Review-Befund (MAJOR): window.fetch/response.json() verwerfen sich bei JEDEM Netzwerkfehler
            // (Wi-Fi weg, Proxy-Reset, TLS-Abbruch) oder einer nicht-JSON-2xx-Antwort -- ohne try/finally
            // liefe die Exception als unbehandelte Coroutine-Exception durch AppScope (blosser
            // SupervisorJob, kein CoroutineExceptionHandler) und setUploadInProgress(false) am Ende liefe
            // NIE, der Knopf bliebe fuer den Rest des Anrufs auf "Wird hochgeladen …" haengen.
            try {
                val normalized =
                    runCatching { normalizeBackgroundForUpload(file) }.getOrDefault(NormalizeBackgroundResult.Failed)
                val blob =
                    when (normalized) {
                        is NormalizeBackgroundResult.Ok -> normalized.blob
                        NormalizeBackgroundResult.TooSmall -> {
                            // Lokale, comfort-only Vorabpruefung -- derselbe Text wie der server-seitige
                            // 422-Fall, VOR jedem Netzwerk-Byte (Umsetzungsplan Abschnitt 5.5 "Hochladen").
                            backgroundSection.showStatus(conferenceBackgroundUploadErrorText(422))
                            return@launch
                        }
                        NormalizeBackgroundResult.TooLarge -> {
                            // Derselbe Text wie der server-seitige 413-Fall (Review-Befund) -- der
                            // Roh-Upload-Deckel greift lokal genauso wie server-seitig.
                            backgroundSection.showStatus(conferenceBackgroundUploadErrorText(413))
                            return@launch
                        }
                        NormalizeBackgroundResult.Failed -> {
                            backgroundSection.showStatus(tr("Hochladen fehlgeschlagen."))
                            return@launch
                        }
                    }
                val result =
                    try {
                        ConferenceBackgroundHttp.upload(blob)
                    } catch (e: Throwable) {
                        backgroundSection.showStatus(tr("Hochladen fehlgeschlagen."))
                        return@launch
                    }
                when (result) {
                    is CustomBackgroundUploadResult.Ok -> {
                        val list = runCatching { rpcService<IConferenceBackgroundService>().listMine() }.getOrNull()
                        list?.let { backgroundSection.setCustomImages(it) }
                        runCatching {
                            backgroundController.select(
                                choice = ConferenceBackgroundChoice.Custom(result.id),
                                track = localCameraTrack?.let(::LiveKitBackgroundTrack),
                            )
                        }
                    }
                    is CustomBackgroundUploadResult.Failed -> {
                        backgroundSection.showStatus(conferenceBackgroundUploadErrorText(result.status))
                    }
                }
            } finally {
                backgroundSection.setUploadInProgress(false)
            }
        }
    }
    onBackgroundDeleteCustom = { imageId ->
        AppScope.launch {
            // Review-Befund (MAJOR): ConferenceBackgroundHttp.delete wirft bei einem Netzwerkfehler statt
            // `false` zurueckzugeben -- ohne dieses try/catch liefe der "Löschen fehlgeschlagen."-Zweig nur
            // bei einem HTTP-Fehler, nie bei einem Netzwerkfehler, und die Exception verschwaende als
            // unbehandelte Coroutine-Exception ohne jede Rueckmeldung.
            val deleted =
                try {
                    ConferenceBackgroundHttp.delete(imageId)
                } catch (e: Throwable) {
                    false
                }
            if (deleted) {
                val list = runCatching { rpcService<IConferenceBackgroundService>().listMine() }.getOrNull()
                list?.let { backgroundSection.setCustomImages(it) }
                runCatching {
                    backgroundController.onCustomImageDeleted(
                        imageId = imageId,
                        track = localCameraTrack?.let(::LiveKitBackgroundTrack),
                    )
                }
            } else {
                backgroundSection.showStatus(tr("Löschen fehlgeschlagen."))
            }
        }
    }

    // Deterministisches Aufräumen NACH jedem bewussten Verlassen (Audit-Befund B1: die Reihenfolge ist
    // sicherheitsrelevant). `room.disconnect(stopTracks = true)` -> `LocalTrack.stop()` ->
    // `processor.destroy()` räumt ohnehin auf (verifiziert gegen livekit-client 2.21.0); deshalb wird
    // ZUERST getrennt und erst danach dies aufgerufen -- dann ist es ein billiger No-op. Vorher lief es
    // davor und wartete über `ConferenceBackgroundController.dispose` bis zu ~13 s hinter einem hängenden
    // Effektladen, während Kamera und Mikrofon weiter sendeten und die Oberfläche schon "verlassen" sagte
    // (dieselbe Fehlerklasse wie die früher behobene "verwaiste Live-Session mit aktiver Kamera/Mikrofon",
    // siehe `onDisconnected` oben). `dispose` nimmt inzwischen zusätzlich den Mutex nicht mehr.
    suspend fun disposeBackgroundEffects() {
        // V1.9.129: the overlay side first (the drawing step ends, bitmaps close, the preview stream is detached) -- no await, nothing here waits.
        runCatching { overlayController?.dispose() }
        runCatching { overlaySection.dispose() }
        // V1.9.142: the camera filter side the same way (the stage releases its GPU resources and the face detector, the preview is detached).
        runCatching { cameraFilterController?.dispose() }
        runCatching { cameraFilterSection.dispose() }
        runCatching { backgroundController.dispose(localCameraTrack?.let(::LiveKitBackgroundTrack)) }
        localCameraTrack = null
    }

    // V1.9.69 -- ONE token attempt for a deliberate "Hier fortsetzen"/"Erneut beitreten" click. Breakout: the breakout token. Main room:
    // the re-join token (works for guests too and adds no second participation row); only a MEMBER falls back to `joinRoom` (a guest
    // would need a fresh consent there and goes through the guest lobby instead).
    // A breakout whose assignment was recalled meanwhile refuses the breakout token; then the person belongs in the main room, so the
    // fallback returns the MAIN target together with its token (otherwise the card's primary action would stay dead).
    // V1.9.280 -- the server asks THIS member to acknowledge the capture consent that was switched on after they entered. One dialog at a time; it closes
    // only when the server accepted the acknowledgment (a later ask opens it again). "Ablehnen" leaves the room the normal way; nothing about the refusal is stored.
    fun askMemberCaptureConsent() {
        val eventId = joinToken.eventId ?: return
        if (leaving) return
        // one dialog at a time; a repeated ask never moves the focus of a person who is reading or ticking
        if (eventConsentDialog?.isOpen == true) return
        AppScope.launch {
            val notice = guarded { rpcService<IEventService>().getEventCaptureState(eventId) }?.notice ?: return@launch
            if (leaving || eventConsentDialog?.isOpen == true) return@launch
            eventConsentDialog =
                showInRoomCaptureConsent(
                    parent = callPanel,
                    notice = notice,
                    onAccept = { input ->
                        val accepted =
                            guarded {
                                try {
                                    rpcService<IEventService>().acknowledgeEventCaptureInRoom(eventId, input)
                                    InRoomAcceptResult.ACCEPTED
                                } catch (e: EventCaptureNoticeOutdatedException) {
                                    InRoomAcceptResult.OUTDATED
                                }
                            }
                        if (accepted == InRoomAcceptResult.ACCEPTED) EventCaptureConsentMemory.remember(eventId, input)
                        accepted ?: InRoomAcceptResult.FAILED
                    },
                    onDecline = {
                        notifyInfo(
                            tr(
                                "Sie haben den Raum verlassen. Solange Aufzeichnung und Übertragung erlaubt sind, ist eine Teilnahme nur mit Zustimmung möglich.",
                            ),
                        )
                        eventConsentLeaveRef()
                    },
                    reloadNotice = { guarded { rpcService<IEventService>().getEventCaptureState(eventId) }?.notice },
                )
        }
    }

    suspend fun resumeToken(): Pair<ConferenceCallTarget, ConferenceJoinTokenDto>? {
        if (target is ConferenceCallTarget.BreakoutRoom) {
            guarded { rpcService<IConferenceBreakoutService>().requestBreakoutJoinToken(target.breakoutRoomId) }
                ?.let { return target to it }
            return guarded { rpcService<IConferenceBreakoutService>().rejoinMainRoomToken(target.parentRoom.id) }
                ?.let { ConferenceCallTarget.MainRoom(target.parentRoom) to it }
        }
        val token =
            guarded { rpcService<IConferenceBreakoutService>().rejoinMainRoomToken(room.id) }
                ?: if (isConferenceConsentRequired(
                        AppState.session,
                    )
                ) {
                    null
                } else {
                    guarded { rpcService<IConferenceService>().joinRoom(room.id) }
                }
        return token?.let { target to it }
    }

    // V1.9.69 -- the connection stopped and must not come back by itself (same account joined elsewhere, or the automatic re-join
    // guard ran out). Order matters: tracks off and the session gone BEFORE the card renders, and the state terminal so the
    // navigation guard does not claim "conference running". Deliberately NO `leaveRoom` (it would close the participation of the
    // MEMBER id and with it that of the device that is legitimately still in the call) and NO `notifyInfo` (the card says it).
    suspend fun stopAndShowNotice(kind: ConnectionStoppedKind) {
        runCatching { session.disconnect() }
        setActiveSession(null)
        cleanupFullscreen()
        transition(ConferenceConnectionEvent.ResolvedAsEnded)
        if (ConferenceDock.isAttached) document.title = baseDocumentTitle
        callPanel.removeAll()
        callPanel.conferenceConnectionStoppedNotice(
            kind = kind,
            onResume = {
                rejoinGuard.reset()
                val resumed = resumeToken()
                if (resumed == null || !ConferenceDock.isCurrent(dockGeneration)) {
                    false
                } else {
                    ConferenceDock.dispatch(DockEvent.ReEntered)
                    enterCall(
                        resumed.first,
                        resumed.second,
                        lobbyPanel,
                        callPanel,
                        setActiveSession,
                        rejoinGuard,
                        onReturnedToLobby,
                        conferenceInitialDevices(ConferenceDock.lastDeviceIntent),
                    )
                    true
                }
            },
            onOverview = {
                returnToLobby(
                    callPanel = callPanel,
                    lobbyPanel = lobbyPanel,
                    setActiveSession = setActiveSession,
                    onReturnedToLobby = onReturnedToLobby,
                    originalTitle = baseDocumentTitle,
                )
            },
        )
        // V1.9.70: the card is the end state; with the view undocked the mini bar shows it (and offers the way back to this card)
        ConferenceDock.dispatch(
            DockEvent.Stopped(
                when (kind) {
                    ConnectionStoppedKind.Displaced -> DockStopReason.DUPLICATE_IDENTITY
                    ConnectionStoppedKind.LoopStopped -> DockStopReason.REJOIN_EXHAUSTED
                },
            ),
        )
    }

    // V1.9.108 -- the server's moderation signals. They only INFORM: nothing here switches a microphone on, and the lock itself is
    // read from the permission (`onLocalMicrophonePermission`), not from a packet.
    fun handleModerationSignal(signal: ConferenceModerationSignal) {
        when (signal) {
            ConferenceModerationSignal.Muted -> {
                tiles[joinToken.identity]?.let { local ->
                    local.mutedByModeration = true
                    // mirror the server's mute right away (the track-muted event normally arrives as well)
                    micEnabled = false
                    setTileMic(local, false)
                    local.mutedByModeration = true
                    refreshRoster()
                }
                updateMicButtonState()
                notices.showMuted()
            }
            is ConferenceModerationSignal.MutedPeer ->
                if (canModerate) {
                    tiles[signal.memberId]?.let { entry ->
                        entry.mutedByModeration = true
                        refreshRoster()
                    }
                }
            ConferenceModerationSignal.UnmuteRequest ->
                // never forced: the band offers the person's OWN toggle; a microphone that is on already needs no request
                if (!micEnabled && microphonePermitted) notices.showUnmuteRequest { if (!micEnabled) toggleMicRef() }
            ConferenceModerationSignal.ReactionsOn, ConferenceModerationSignal.ReactionsOff -> {
                roomReactionsEnabled = signal == ConferenceModerationSignal.ReactionsOn
                reactionPopover.setEnabled(roomReactionsEnabled)
                moderationPanel?.setReactions(roomReactionsEnabled)
                if (!canModerate && !roomReactionsEnabled) {
                    notices.announce(gettext("Reaktionen sind in diesem Raum ausgeschaltet."), assertive = false)
                }
            }
            // V1.9.254: the pause mode started / ended -- read the recording and stream state again (the packet carries no state)
            ConferenceModerationSignal.CapturePauseChanged -> AppScope.launch { onMediaStatusPush() }
            ConferenceModerationSignal.Lock, ConferenceModerationSignal.Unlock -> {
                roomMayUnmute = signal == ConferenceModerationSignal.Unlock
                moderationPanel?.setState(roomMuteOnJoin, roomMayUnmute)
                if (!canModerate) conferenceModerationAnnouncement(signal)?.let { notices.announce(it, assertive = false) }
                refreshRoster()
            }
        }
    }

    sendReactionRef = { reaction -> session.sendConferenceReaction(reaction) }

    session =
        LiveKitRoomSession(
            onHandQueue = { dto -> handController?.onBroadcast(dto) },
            onTimer = { dto -> timerController?.onPacket(dto) },
            onConferenceReaction = { identity, reaction ->
                if (roomReactionsEnabled && reactionReceiveGuard.admit(identity)) showReaction(identity, reaction)
            },
            onRemoteTrackMuteChanged = { identity, source, muted ->
                if (source == "microphone") tiles[identity]?.let { setRemoteMicMuted(it, muted) }
            },
            onModerationSignal = { signal -> handleModerationSignal(signal) },
            onEventCapture = { live -> eventCaptureBanner?.render(live) },
            onEventCaptureAsk = { askMemberCaptureConsent() },
            onEventCaptureCount = { count ->
                consentCount?.render(count)
                // the start buttons follow the numbers (aria-disabled + the reason line), never a surprise refusal after the click
                updateRecordButtonLabel()
                updateStreamButtonsVisibility()
                updateCaptureReasonLine()
            },
            onLocalMicrophonePermission = { allowed ->
                val before = microphonePermitted
                microphonePermitted = allowed
                if (!allowed && micEnabled) {
                    micEnabled = false
                    tiles[joinToken.identity]?.let { setTileMic(it, false) }
                }
                updateMicButtonState()
                refreshRoster()
                if (allowed && !before) notices.announce(tr("Sie können Ihr Mikrofon wieder einschalten."), assertive = false)
                if (!allowed && before && !canModerate) {
                    notices.announce(tr("Die Moderation hat das Einschalten der Mikrofone gesperrt."), assertive = false)
                }
            },
            onRemoteTrack = { identity, displayName, track, publication ->
                // ELB-Test-Fix 2026-09-27 (Befund 7): idempotent -- `track.attach()` without an
                // argument creates a NEW media element on every call and keeps every earlier one in
                // the SDK's `attachedElements` list. This handler is now reached both from the live
                // `TrackSubscribed` event AND from `session.resyncRoster()` after a reconnect, so any
                // element a previous invocation created for this very track is detached and dropped
                // first. Without this, a resync would append a SECOND hidden `<audio>` per remote
                // microphone (the same voice played twice) and leak the old `<video>`.
                track.detach().forEach { el -> el.parentNode?.removeChild(el) }
                when (conferenceTileKind(publication.source)) {
                    ConferenceTileKind.SCREEN_SHARE -> showScreenShareStage(identity, displayName, track)
                    ConferenceTileKind.CAMERA, ConferenceTileKind.OTHER -> {
                        val entry = ensureTile(identity, displayName)
                        val mediaElement = track.attach()
                        if (track.kind == "video") {
                            if (publication.source == "camera") remoteCameraPublications[identity] = publication
                            setTileVideo(entry, mediaElement)
                        } else {
                            mediaElement.style.cssText = "display:none;"
                            // V1.9.70: a media element pauses when it leaves the document. The audio lives in the permanent container
                            // outside the KVision root, not in the tile, so it keeps playing while the view is undocked.
                            ConferenceDock.audioContainer.appendChild(mediaElement)
                            // V1.9.108: the real mute state at subscription (`TrackMuted` events follow)
                            entry.micMuted = publication.isMuted
                            setTileMic(entry, true)
                        }
                    }
                }
            },
            onRemoteTrackGone = { identity, track, publication ->
                when (conferenceTileKind(publication.source)) {
                    ConferenceTileKind.SCREEN_SHARE -> hideScreenShareStageIfCurrent(identity, track)
                    ConferenceTileKind.CAMERA, ConferenceTileKind.OTHER -> {
                        track.detach().forEach { el -> el.parentNode?.removeChild(el) }
                        val entry = tiles[identity]
                        if (track.kind == "video") remoteCameraPublications.remove(identity)
                        if (entry != null) {
                            if (track.kind == "video") setTileVideo(entry, null)
                            if (track.kind == "audio") {
                                entry.micMuted = false
                                setTileMic(entry, false)
                            }
                        }
                    }
                }
            },
            onParticipantJoined = { identity, displayName ->
                ensureTile(identity, displayName)
                // Wave 5, security-audit fix -- see scheduleGuestHomeserverRefresh KDoc "DoS
                // amplification": debounced/coalesced, NOT one direct RPC per join event.
                scheduleGuestHomeserverRefresh()
            },
            onParticipantLeft = { identity -> removeTile(identity) },
            onPresenceJoin = { event -> handlePresence(PresenceSoundKind.JOIN, event) },
            onPresenceLeave = { event -> handlePresence(PresenceSoundKind.LEAVE, event) },
            onLocalVideoTrack = { track ->
                val entry = ensureTile(joinToken.identity, joinToken.displayName, isLocal = true)
                setTileVideo(entry, track?.attach())
                // V1.4.23 -- Kamera an: Track merken und den gewählten Effekt anwenden (idempotent, siehe
                // `ConferenceBackgroundController.onLocalCameraTrack`; deckt auch "Effekt bei ausgeschalteter
                // Kamera gewählt", bei dem `LocalTrackPublished` nicht erneut feuert). Kamera aus: `null`.
                localCameraTrack = track?.unsafeCast<LocalVideoTrack>()
                // Audit-Befund N7: `runCatching` wie bei `disposeBackgroundEffects` -- der Aufruf endet über
                // `onStateChanged` in DOM-Arbeit.
                localCameraTrack?.let { live ->
                    AppScope.launch {
                        runCatching { backgroundController.onLocalCameraTrack(LiveKitBackgroundTrack(live)) }
                        runCatching { overlayController?.onCameraTrack() }
                        runCatching { cameraFilterController?.onCameraTrack() }
                    }
                }
                runCatching { overlaySection.refreshPreview() }
            },
            // V1.4.23 -- Gürtel und Hosenträger: (Re-)Publish der eigenen Kamera (Reconnect, Geräte-Restart);
            // ein gesetzter Prozessor überlebt das ohnehin, die Anwendung ist idempotent. KEIN zweites
            // `attach()` -- die Selbstansicht bleibt allein bei `onLocalVideoTrack`.
            // V1.9.114 -- the own microphone was (re-)published: the remembered noise suppression is applied again (idempotent).
            onLocalMicrophoneTrackPublished = {
                AppScope.launch { runCatching { noiseSuppressionController.onMicTrackPublished() } }
            },
            onLocalCameraTrackPublished = { track ->
                val live = track.unsafeCast<LocalVideoTrack>()
                localCameraTrack = live
                AppScope.launch {
                    runCatching { backgroundController.onLocalCameraTrack(LiveKitBackgroundTrack(live)) }
                    runCatching { overlayController?.onCameraTrack() }
                    runCatching { cameraFilterController?.onCameraTrack() }
                }
            },
            // Bug fix (GitHub issue #3, "Audio Mute and Camera Toggle Controls Are Unreliable") --
            // see LiveKitRoomSession KDoc "Local mute state is event-driven, never purely optimistic".
            // The click handlers below still flip `micEnabled`/`cameraEnabled` optimistically for
            // instant feedback; this callback is the authoritative correction for every OTHER cause
            // LiveKit can change a local track's mute state (reconnect re-publish, device error,
            // mid-call permission revocation) -- redundant-but-harmless when it merely confirms what
            // the click handler already set.
            onLocalTrackMuteChanged = { source, muted ->
                when (source) {
                    "microphone" -> {
                        micEnabled = !muted
                        setTileMic(tiles.getValue(joinToken.identity), micEnabled)
                        updateMicButtonState()
                    }
                    "camera" -> {
                        cameraEnabled = !muted
                        updateCameraButtonState()
                    }
                }
            },
            // Wave 3, D8: the raw pushed boolean is used PURELY as an instant "something changed, go
            // check" trigger -- see [onMediaStatusPush] KDoc for the full rationale (finding 7:
            // LiveKit's `active_recording` flag is true for a STREAMING-only egress too, so the
            // pre-Wave-3 version of this callback, which trusted the boolean directly, would show a
            // false "Aufzeichnung läuft" the moment a stream-only egress started). Fires both on
            // every live transition AND once, synchronously, right after connect
            // (`LiveKitRoomSession.connect`'s own "late-joiner seed", D4).
            onRecordingStatusChanged = { _ -> AppScope.launch { onMediaStatusPush() } },
            // Wave 4, D3 -- ONLY updates the timestamp map, never calls `applyConferenceGridReflow`
            // directly: see file KDoc "D3" for why the periodic sweep (not this raw, sub-second-firing
            // push) is the sole reflow trigger.
            onActiveSpeakersChanged = { identities ->
                val now = Clock.System.now().toEpochMilliseconds()
                identities.forEach { identity -> lastSpokeAtMs[identity] = now }
                // V1.9.85: the mark is applied synchronously (no wait for the beat) and has its own state, see `speakingMark`
                speakingMark.onReport(identities, now)
                applySpeakingMarks(now)
                ensureSpeakingTick()
                // V1.9.115: the smoothing of the speaker views gets the raw report; the layout itself follows on the beat / the sweep
                viewController.onSpeakers(now, identities)
                ensureViewBeat()
            },
            // V1.3.x Geräteauswahl -- nur UI-Sync (das Dropdown zeigt an, was LiveKit selbst gerade
            // aktiv hat), NIEMALS `localStorage` schreiben hier -- das passiert ausschließlich im
            // `select.subscribe {}`-Handler nach einem NUTZERGETRIEBENEN, erfolgreichen Wechsel.
            onActiveDeviceChanged = { kind, deviceId -> applyActiveDeviceToSelect(kind, deviceId) },
            // Hotplug-Signal -- re-enumeriert alle Geräte-Dropdowns, respektiert dabei einen gerade
            // fokussierten Select (siehe `deviceRefreshGate` Deklaration oben).
            onMediaDevicesChanged = { AppScope.launch { refreshDeviceOptions(preserveFocusedSelect = true) } },
            // Review fix (GitHub Issue #2 review, "dupliziertes + falsch formuliertes Fehler-Toast")
            // -- deliberately NO toast here any more, for `kind != null` as much as for `kind ==
            // null`. `RoomEvent.MediaDevicesError` (relayed here verbatim) is the SAME event this
            // codebase's own `LiveKitRoomSession.setCamera`/`.setMicrophone` calls ALWAYS trigger on
            // an activation failure (verified against the vendored `livekit-client.esm.mjs` --
            // `setTrackEnabled` is the sole emitter for `microphone`/`camera`, fired synchronously
            // BEFORE the same failure re-throws into those two methods' own `catch` block), so the
            // call sites below (`session.setMicrophone(true)`/`.setCamera(true)` at join, and each
            // mic/camera button's `onClick`) already show the ONE accurate, correctly-worded toast
            // via `conferenceDeviceEnableErrorMessage` and that method's own `ConferenceDeviceFailure?`
            // return value -- a second toast from here would always be either an outright DUPLICATE
            // or (the pre-fix bug) a wrong claim that a device SWITCH failed when no switch was ever
            // attempted. This callback stays wired purely so `LiveKitRoomSession`'s constructor keeps
            // relaying the raw SDK event for any future kind-specific need, not because anything here
            // currently consumes it for `kind != null`. `kind == null` (the overwhelming majority of
            // sources `sourceToKind(...)` has no mapping for, e.g. screen share) was already
            // deliberately toast-free before this fix and stays that way.
            onMediaDevicesError = { _, _ -> },
            onChat = { message -> appendChatLine(message.senderDisplayName, message.text, isOwn = false) },
            // V1.9.25 -- "look again" from the data channel (payload never read, throttled to 2 s by the session); this side adds its own
            // 1 s minimum gap and the one-request-in-flight rule.
            onVoteNudge = { voteController?.nudge() },
            onRoomPollNudge = { pollController?.nudge() },
            // V1.0 Wave 7 "Whiteboard" -- see LiveKitRoomSession KDoc "Whiteboard trust boundary".
            // `whiteboardController` is `null` only in the brief window before the connect-success
            // block below constructs it -- no preview/commit packet can arrive before then, since
            // the data channel does not exist until `session.connect(...)` itself has resolved.
            onWhiteboardPreview = { authorMemberId, _, stroke -> whiteboardController?.applyPreview(authorMemberId, stroke) },
            onWhiteboardCommit = { authorMemberId, _, stroke -> whiteboardController?.applyCommit(authorMemberId, stroke) },
            // V1.0 Wave 8 "Geteilte Notizen" -- see LiveKitRoomSession KDoc "Notes trust boundary".
            // `notesController` is `null` only in the brief window before the connect-success block
            // below constructs it -- same reasoning as whiteboardController above.
            onNotesCommit = { authorMemberId, authorDisplayName, broadcast ->
                notesController?.applyCommitBroadcast(authorMemberId, authorDisplayName, broadcast)
            },
            // Wave 4, D10 -- LiveKit's own reconnect signal, relayed verbatim by LiveKitRoomSession
            // (see that class's own KDoc "Reconnect signal").
            onReconnecting = { transition(ConferenceConnectionEvent.ReconnectingSignal) },
            onReconnected = {
                transition(ConferenceConnectionEvent.ReconnectedSignal)
                // V1.9.127: a broadcast may have been lost while the connection was down -- read the queue again
                AppScope.launch { handController?.resync() }
                // V1.9.133: the same for the timer (a pause, an extension or the end may have been missed meanwhile)
                AppScope.launch { timerController?.resync() }
                // ELB-Test-Fix 2026-09-27 (Befund 7): after ANY reconnect, rebuild the remote roster
                // from the SDK's own state -- participants/tracks announced while this client was
                // reconnecting can be lost to the UI (see LiveKitRoomSession.resyncRoster KDoc). Tiles
                // of remote participants the SDK no longer knows are dropped; the local tile is never
                // touched. `runCatching`: a resync must never take the live call down.
                runCatching {
                    val present = session.resyncRoster()
                    tiles.keys.filter { it != joinToken.identity && it !in present }.forEach { removeTile(it) }
                }
            },
            // V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- the SOLE place a "why did I just
            // disconnect" question is answered. `RoomEvent.Disconnected` fires identically whether
            // the CAUSE was a kick, the meeting ending, a moderator assigning this caller to a
            // breakout room, or a moderator recalling them from one -- all four are
            // INDISTINGUISHABLE at this raw LiveKit transport layer, so this callback re-derives the
            // truth from the server on every firing rather than trusting any local guess (the same
            // "never trust a cached authorization/state flag" discipline this codebase applies
            // everywhere else). See [resolvePostDisconnectDestination] KDoc for how the four causes
            // are disambiguated with two cheap RPC calls.
            onDisconnected = { cause ->
                // Security-relevant (D10, unchanged): reachable from BOTH `Connected` and
                // `Reconnecting` -- see `isLive()`'s own KDoc. A second `RoomEvent.Disconnected`
                // firing while the first one's resolution is still in flight (state already
                // `Resolving`) must not launch a SECOND resolution race; `isLive()` excludes that too.
                //
                // Security-audit fix (MAJOR, "Relay-Retry läuft gegen ConferenceScreen.onDisconnected:
                // verwaiste Live-Session mit aktiver Kamera/Mikrofon") -- narrowed from
                // "not Ended/Resolving" to `isLive()` (Connected/Reconnecting only), matching exactly
                // the two states `conferenceConnectionReduce` itself handles `DisconnectedSignal` for
                // (see that function's `Connected`/`Reconnecting` branches; every other state's branch
                // already ignores it, `Connecting` included). The pre-fix guard let `Connecting`
                // through: `LiveKitRoomSession.connect`'s up-to-15s relay-fallback retry (see that
                // method's own KDoc "Relay fallback") can raise a SYNCHRONOUS `RoomEvent.Disconnected`
                // from the peer-connection-timeout path BEFORE its own `connect()` promise ever rejects
                // -- `connectionState` stays `Connecting` for that entire retry (see `onRelayFallback`
                // callback above, "connectionState stays Connecting throughout"), so this callback used
                // to launch a SECOND `resolvePostDisconnectDestination` -> `enterCall` race against the
                // still-running first attempt. If the relay retry then won that race, the caller
                // (`enterCall`'s own `connect()` call site below) would go on to call
                // `session.setMicrophone(true)`/`.setCamera(true)` on a session `setActiveSession` no
                // longer points at -- a live, unreachable camera/microphone with no UI and no
                // "Verlassen" button, since `beforeunload`/`pagehide` only ever tears down
                // `activeSession`. Restricting to `Connected`/`Reconnecting` closes that window
                // entirely: a genuine kick/end/breakout-assignment always arrives while one of those two
                // states holds, never while a connection attempt (including its relay retry) is still
                // in flight.
                if (connectionState.isLive()) {
                    transition(ConferenceConnectionEvent.DisconnectedSignal)
                    AppScope.launch {
                        // V1.4.23, Folge-Audit Punkt 3: der EINZIGE Ausgang, der bisher ohne
                        // `disposeBackgroundEffects()` auskam -- Kick, "für alle beendet",
                        // Breakout-Zuweisung und -Rückholung laufen alle hier durch, nicht über die drei
                        // Knöpfe unten. Billig, weil der Prozessor durch die Trennung ohnehin schon
                        // zerstört ist; der Punkt ist, den Controller stillzulegen: ohne das könnte ein
                        // noch laufender Anwendungsversuch danach seine Fehlermeldung ("Hintergrundeffekt
                        // konnte nicht ...") in den NEUEN Raum oder in die Lobby hinein zeigen und auf
                        // einem Track herumräumen, der zu dieser Ansicht nicht mehr gehört.
                        disposeBackgroundEffects()
                        // V1.9.69: DUPLICATE_IDENTITY is decided BEFORE any RPC (nothing to resolve, and in a breakout
                        // `requestBreakoutJoinToken` would restart the loop through the breakout path).
                        val resolved =
                            if (cause == DisconnectCause.DuplicateIdentity) null else resolvePostDisconnectDestination(room)
                        // ended hard (sign-out, language change) while the question was on its way: nothing to hand over to
                        if (!ConferenceDock.isCurrent(dockGeneration)) return@launch
                        when (val action = decideAfterDisconnect(cause, resolved, rejoinGuard::tryConsume)) {
                            PostDisconnectAction.Displaced -> stopAndShowNotice(ConnectionStoppedKind.Displaced)
                            PostDisconnectAction.LoopStopped -> stopAndShowNotice(ConnectionStoppedKind.LoopStopped)
                            PostDisconnectAction.Ended -> {
                                transition(ConferenceConnectionEvent.ResolvedAsEnded)
                                // undocked, the mini bar is the message (no toast over an unrelated page)
                                if (ConferenceDock.isAttached) {
                                    notifyInfo(tr("Die Besprechung wurde beendet oder die Verbindung getrennt."))
                                }
                                returnToLobby(
                                    callPanel = callPanel,
                                    lobbyPanel = lobbyPanel,
                                    setActiveSession = setActiveSession,
                                    onReturnedToLobby = onReturnedToLobby,
                                    originalTitle = baseDocumentTitle,
                                    dockOutcome = DockStopReason.ENDED,
                                    onBeforeReturn = ::cleanupFullscreen,
                                )
                            }
                            is PostDisconnectAction.Breakout -> {
                                val destination = action.destination
                                val breakoutToken =
                                    guarded {
                                        rpcService<IConferenceBreakoutService>()
                                            .requestBreakoutJoinToken(destination.assignment.breakoutRoomId)
                                    }
                                if (breakoutToken == null) {
                                    // Assignment already recalled again / no longer valid by the time
                                    // this call landed -- same "server says no" -> Ended fallback
                                    // every other guarded {} failure in this function already takes.
                                    transition(ConferenceConnectionEvent.ResolvedAsEnded)
                                    returnToLobby(
                                        callPanel = callPanel,
                                        lobbyPanel = lobbyPanel,
                                        setActiveSession = setActiveSession,
                                        onReturnedToLobby = onReturnedToLobby,
                                        originalTitle = baseDocumentTitle,
                                        dockOutcome = DockStopReason.ENDED,
                                        onBeforeReturn = ::cleanupFullscreen,
                                    )
                                } else {
                                    notifyInfo(
                                        gettext(
                                            "Sie wurden dem Breakout-Raum \"%1\" zugewiesen.",
                                            destination.assignment.breakoutRoomLabel,
                                        ),
                                    )
                                    setActiveSession(null)
                                    // V1.2.9, review fix -- direct re-entry (no Lobby round-trip),
                                    // so `cleanupFullscreen()` is not reached via `returnToLobby`'s
                                    // `onBeforeReturn` here. Must run BEFORE `enterCall` declares a
                                    // fresh `panelState`/listener pair, same discipline as every
                                    // `returnToLobby(...)` call site above.
                                    cleanupFullscreen()
                                    if (!ConferenceDock.isCurrent(dockGeneration)) return@launch
                                    ConferenceDock.dispatch(DockEvent.ReEntered)
                                    enterCall(
                                        ConferenceCallTarget.BreakoutRoom(
                                            breakoutRoomId = destination.assignment.breakoutRoomId,
                                            label = destination.assignment.breakoutRoomLabel,
                                            parentRoom = destination.parentRoom,
                                        ),
                                        breakoutToken,
                                        lobbyPanel,
                                        callPanel,
                                        setActiveSession,
                                        rejoinGuard,
                                        onReturnedToLobby,
                                        conferenceInitialDevices(ConferenceDock.lastDeviceIntent),
                                    )
                                }
                            }
                            is PostDisconnectAction.RejoinMain -> {
                                val destination = action.destination
                                val mainToken =
                                    guarded { rpcService<IConferenceBreakoutService>().rejoinMainRoomToken(destination.parentRoom.id) }
                                if (mainToken == null) {
                                    // No longer holds an open participation (e.g. was actually
                                    // kicked, not recalled) -- same fallback as above.
                                    transition(ConferenceConnectionEvent.ResolvedAsEnded)
                                    returnToLobby(
                                        callPanel = callPanel,
                                        lobbyPanel = lobbyPanel,
                                        setActiveSession = setActiveSession,
                                        onReturnedToLobby = onReturnedToLobby,
                                        originalTitle = baseDocumentTitle,
                                        dockOutcome = DockStopReason.ENDED,
                                        onBeforeReturn = ::cleanupFullscreen,
                                    )
                                } else {
                                    notifyInfo(tr("Sie wurden in den Hauptraum zurückgeholt."))
                                    setActiveSession(null)
                                    // V1.2.9, review fix -- same direct-re-entry cleanup as the
                                    // `Breakout` branch above.
                                    cleanupFullscreen()
                                    if (!ConferenceDock.isCurrent(dockGeneration)) return@launch
                                    ConferenceDock.dispatch(DockEvent.ReEntered)
                                    enterCall(
                                        ConferenceCallTarget.MainRoom(destination.parentRoom),
                                        mainToken,
                                        lobbyPanel,
                                        callPanel,
                                        setActiveSession,
                                        rejoinGuard,
                                        onReturnedToLobby,
                                        conferenceInitialDevices(ConferenceDock.lastDeviceIntent),
                                    )
                                }
                            }
                        }
                    }
                }
            },
            // Bug fix (ELB board-member report, 2026-09-10, "in some browsers audio and video do not
            // start at all") -- see LiveKitRoomSession.connect KDoc "Relay fallback". Fires exactly
            // once, right before the single automatic relay-only retry starts; swaps the status line
            // to accurate copy for the (up to 15 s longer) second attempt. Deliberately NOT a new
            // ConferenceConnectionState -- connectionState stays Connecting throughout, this only
            // changes the displayed text, and renderConnectionState() overwrites it again on the very
            // next real transition (success, failure, or a later reconnect), same "the ONE place
            // connectionState mutates" discipline this file's D10 KDoc already establishes.
            onRelayFallback = {
                connectionStatusLine.content = tr("Verbindung wird über einen Relay-Server erneut aufgebaut …")
            },
        )
    setActiveSession(session)
    nudgeSink = { session.sendVoteNudge() }

    // Seed the local tile immediately (D8: the initial roster must render instantaneously and
    // completely, not "populate" one-by-one after landing) so the caller sees their own tile even
    // before the camera/microphone requests below resolve.
    ensureTile(joinToken.identity, joinToken.displayName, isLocal = true)
    setTileMic(tiles.getValue(joinToken.identity), micEnabled)

    AppScope.launch {
        transition(ConferenceConnectionEvent.ConnectRequested)
        // `session.connect(...)` returns a ConferenceConnectFailure? now (null == success), the SAME
        // "null means success" convention `setMicrophone`/`setCamera` already use (see the
        // `guarded { setMicrophone(true) }` call site below) -- see LiveKitRoomSession.connect KDoc
        // "@return". This reading is only safe because `connect()` deliberately NEVER throws (a
        // CancellationException aside, which `guarded {}` re-throws rather than swallowing) -- so
        // `guarded {}`'s own catch-all path is unreachable here, and its `null` return can ONLY mean
        // "connect() itself returned null", i.e. success. Do NOT add an `?: ConferenceConnectFailure.OTHER`
        // fallback here -- that would collapse a genuine success back into a false failure, exactly the
        // `guarded{}`-vs-"null==success" collision `setCamera`'s own KDoc documents as a round-2
        // regression this file already fixed once.
        val connectFailure = guarded { session.connect(joinToken.serverUrl, joinToken.token, joinToken.turnServers) }
        if (connectFailure != null) {
            // ended hard while connecting (sign-out, language change): the dock already cleaned up, nothing to report
            if (!ConferenceDock.isCurrent(dockGeneration)) return@launch
            notifyError(conferenceConnectErrorMessage(connectFailure))
            transition(ConferenceConnectionEvent.ConnectFailed(connectFailure.name))
            setActiveSession(null)
            returnToLobby(
                callPanel = callPanel,
                lobbyPanel = lobbyPanel,
                setActiveSession = setActiveSession,
                onReturnedToLobby = onReturnedToLobby,
                originalTitle = baseDocumentTitle,
                dockOutcome = DockStopReason.CONNECT_FAILED,
                onBeforeReturn = ::cleanupFullscreen,
            )
            return@launch
        }
        if (!ConferenceDock.isCurrent(dockGeneration)) {
            // ended hard while connecting: this session must not stay open with a device on
            runCatching { session.disconnect() }
            return@launch
        }
        transition(ConferenceConnectionEvent.ConnectSucceeded)
        // V1.9.25 -- the ballots of the room (see `voteController`)
        voteController?.start()
        pollController?.start()
        meetingController?.start()
        // Wave 5 -- see refreshGuestHomeservers KDoc "called once right after connect succeeds".
        refreshGuestHomeservers()
        // V1.9.127 -- the raised hands: a person who joins late (or reloads) reads the queue once; afterwards the broadcasts keep it current
        handController?.resync()
        // V1.9.133 -- the timer: a person who joins late (or reloads) reads it once; afterwards the broadcasts keep it current
        timerController?.resync()
        // V1.0 Wave 7 "Whiteboard" -- constructed once per connect (mirrors the roster/recording-
        // status "seed once per connect" pattern), NOT gated on the panel being open, so it is
        // instantly ready the moment a participant opens it -- see
        // IConferenceWhiteboardService.getWhiteboardState KDoc "late-joiner seed".
        // Review fix: gated on `!isBreakout`, matching `whiteboardToggleButton`'s own gate above --
        // `whiteboardController` simply stays `null` for the lifetime of a breakout call, which the
        // `onWhiteboardPreview`/`onWhiteboardCommit` callbacks above already handle safely via `?.`.
        if (!isBreakout) {
            whiteboardController =
                ConferenceWhiteboardController(whiteboardPanel, room.id, canModerate, joinToken.identity, session)
            val whiteboardState = guarded { rpcService<IConferenceWhiteboardService>().getWhiteboardState(room.id) }
            if (whiteboardState != null) whiteboardController.applyState(whiteboardState)
            // V1.0 Wave 8 "Geteilte Notizen" -- same "seed once per connect" pattern as
            // whiteboardController immediately above.
            notesController =
                ConferenceNotesController(notesPanel, room.id, canModerate, joinToken.identity, session)
            val notesState = guarded { rpcService<IConferenceNotesService>().getNotesState(room.id) }
            if (notesState != null) notesController.applyState(notesState)
        }
        // Each device independently, each wrapped in its own `guarded {}` -- a missing/denied camera
        // or microphone must not abort the whole call (a member with no working device can still
        // join and watch/listen). The full non-technical D2 permission-preflight UI is explicitly
        // deferred to this wave's next, polish-focused step -- see file KDoc.
        //
        // Bug found and fixed during this wave's own live-browser verification (2026-08-09,
        // reproduced against a real getUserMedia rejection, not merely reasoned about): both
        // `micEnabled`/`cameraEnabled` above default to `true` and the buttons below are created
        // with that same "on" label BEFORE this block ever runs -- if the initial publish attempt
        // fails (denied permission, no device), that default stays wrong forever unless corrected
        // here.
        //
        // Review fix (GitHub Issue #2 review, "dupliziertes + falsch formuliertes Fehler-Toast") --
        // `LiveKitRoomSession.setMicrophone`/`.setCamera` now return a `ConferenceDeviceFailure?`
        // (`null` == success) instead of throwing on a device error, so `guarded {}` here only ever
        // returns `null` for a genuinely unexpected exception, never as this call's own "it failed"
        // signal any more (same convention `wireDeviceSelect`'s `switchDevice` call already used) --
        // a non-null failure is the ONE accurate signal, and the ONLY toast shown for it, see
        // `conferenceDeviceEnableErrorMessage` KDoc for why `onMediaDevicesError` deliberately stays
        // silent now.
        // V1.9.70: only what the person wants is switched on (an automatic re-entry carries their last wish), and never once the call was
        // ended hard in the meantime -- every `await` above is a place where a sign-out or a language change can have happened.
        // V1.9.108: a locked room's token has no microphone source -- the button already says so, no device error for it
        if (!microphonePermitted && micEnabled) {
            micEnabled = false
            setTileMic(tiles.getValue(joinToken.identity), micEnabled)
            updateMicButtonState()
        }
        val micFailure =
            if (micEnabled && ConferenceDock.isCurrent(dockGeneration)) guarded { session.setMicrophone(true) } else null
        val cameraFailure =
            if (cameraEnabled && ConferenceDock.isCurrent(dockGeneration)) guarded { session.setCamera(true) } else null
        if (!ConferenceDock.isCurrent(dockGeneration)) {
            runCatching { session.disconnect() }
            return@launch
        }
        if (micFailure != null) {
            notifyError(conferenceDeviceEnableErrorMessage(ConferenceDeviceKind.MICROPHONE, micFailure))
            micEnabled = false
            setTileMic(tiles.getValue(joinToken.identity), micEnabled)
            updateMicButtonState()
        }
        if (cameraFailure != null) {
            notifyError(conferenceDeviceEnableErrorMessage(ConferenceDeviceKind.CAMERA, cameraFailure))
            cameraEnabled = false
            updateCameraButtonState()
        }
        // V1.3.x Geräteauswahl -- erstes Enumerieren, NACHDEM `micFailure`/`cameraFailure` feststehen:
        // vorher wären Labels leer/generisch (kein Bug, aber unnötig oft im Fallback-Pfad von
        // `conferenceDeviceOptionLabel`), siehe Plan Abschnitt 3.6.
        refreshDeviceOptions()
    }

    // V1.9.70: the click handlers are local functions so the dock's mini bar calls exactly the same code as the buttons of the view.
    fun toggleMic() {
        micButton.disabled = true
        AppScope.launch {
            val desired = !micEnabled
            // Bug found and fixed during this wave's own live-browser verification (2026-08-09): the
            // previous version flipped `micEnabled`/the button label BEFORE awaiting `setMicrophone`
            // and never checked its result -- a permission-denied click made the button claim "on"
            // with nothing actually publishing, no error visible anywhere. This handler now reverts
            // to the truthful state instead of pretending the click succeeded, and shows the ONE
            // accurate error toast itself -- see the join-time block above for why `guarded {}`
            // returning `null` here means SUCCESS (a `ConferenceDeviceFailure?` return value, not an
            // exception, is `setMicrophone`'s failure signal since the review fix).
            val failure = guarded { session.setMicrophone(desired) }
            micButton.disabled = false
            if (failure == null) {
                micEnabled = desired
                setTileMic(tiles.getValue(joinToken.identity), micEnabled)
                updateMicButtonState()
                // V1.4.19 -- nach erteilter Freigabe liefert `enumerateDevices()` erst jetzt echte
                // Geräte-IDs/Labels: Geräteliste neu aufbauen (Mutex `deviceRefreshGate`
                // schützt vor Überlappung).
                if (desired) AppScope.launch { refreshDeviceOptions() }
            } else {
                notifyError(conferenceDeviceEnableErrorMessage(ConferenceDeviceKind.MICROPHONE, failure))
            }
        }
    }
    micButton.onClick {
        // V1.9.124: the microphone starts off, so the first switch-on is a click: a good moment to start the filter's audio context
        NoiseSuppressionWarmup.unlockFromGesture()
        toggleMic()
    }
    toggleMicRef = ::toggleMic

    fun toggleCamera() {
        cameraButton.disabled = true
        AppScope.launch {
            val desired = !cameraEnabled
            // Same fix as micButton.onClick above -- see that handler's comment.
            val failure = guarded { session.setCamera(desired) }
            cameraButton.disabled = false
            if (failure == null) {
                cameraEnabled = desired
                updateCameraButtonState()
                // V1.4.19 -- siehe micButton.onClick: erst nach Freigabe gibt es echte Geräte-IDs.
                if (desired) AppScope.launch { refreshDeviceOptions() }
            } else {
                notifyError(conferenceDeviceEnableErrorMessage(ConferenceDeviceKind.CAMERA, failure))
            }
        }
    }
    cameraButton.onClick { toggleCamera() }

    // V1.2.10 -- `screenShareButton` is now nullable (absent on devices without `getDisplayMedia`,
    // see its own declaration) -- no text/slash-icon feedback (Kare: no FA6 counterpart for
    // "screen-share off"), only the same `.active`-ring treatment `rosterToggleButton`/
    // `chatToggleButton` already use.
    fun toggleScreenShare() {
        val btn = screenShareButton ?: return
        btn.disabled = true
        overflow.recompute()
        AppScope.launch {
            val desired = !screenShareEnabled
            // Same fix as micButton.onClick above -- see that handler's comment.
            val result = guarded { session.setScreenShare(desired) }
            btn.disabled = false
            if (result != null) {
                screenShareEnabled = desired
                if (screenShareEnabled) btn.addCssClass("active") else btn.removeCssClass("active")
                btn.setAttribute("aria-pressed", screenShareEnabled.toString())
                publishDock()
            }
            overflow.recompute()
        }
    }
    screenShareButton?.let { btn ->
        btn.setAttribute("aria-pressed", "false")
        btn.onClick { toggleScreenShare() }
    }

    // V1.3.x Geräteauswahl -- ein nutzergetriebener Dropdown-Wechsel ruft `switchDevice` auf. Die Verdrahtung selbst lebt seit V1.9.272 in
    // `wireConferenceDeviceSelect` (geteilt mit der Gast-Ansicht); hier hängen nur die Besonderheiten dieses Bildschirms dran: der
    // Programmatik-Guard `applyingProgrammaticDeviceValue`, `guarded`, der Fehler-Toast und das Persistieren der `deviceId`.
    fun wireDeviceSelect(
        select: Select,
        kind: ConferenceDeviceKind,
    ) {
        wireConferenceDeviceSelect(
            select = select,
            kind = kind,
            switch = { k, id -> session.switchDevice(k, id) },
            activeId = { k -> session.activeDeviceId(k) },
            isProgrammatic = { applyingProgrammaticDeviceValue },
            setProgrammatic = { applyingProgrammaticDeviceValue = it },
            guarded = { block -> guarded { block() } },
            onFailure = { message -> notifyError(message) },
            // SECURITY: nur die `deviceId` wird persistiert, nie `rawLabel`.
            onApplied = { deviceId -> localStorage[conferenceDeviceStorageKey(kind)] = deviceId },
        )
    }
    wireDeviceSelect(micDeviceSelect, ConferenceDeviceKind.MICROPHONE)
    wireDeviceSelect(cameraDeviceSelect, ConferenceDeviceKind.CAMERA)
    speakerDeviceSelect?.let { wireDeviceSelect(it, ConferenceDeviceKind.SPEAKER) }

    // V1.2.9 Vollbildmodus -- getrieben vom Panel-State-Reducer statt einem losen Boolean-Flag,
    // damit Normalmodus- und Vollbild-Sichtbarkeit unabhängig voneinander geführt werden (D4/D5).
    // V1.9.236 -- on a narrow screen (bottom sheets) and in fullscreen (one rail) the roster, chat and voting panel and the Sitzung panel share
    // the same edge: one at a time
    fun yieldMeetingSheet() {
        if ((narrowQuery.matches || panelState.fullscreen) && meetingPanelOpen) setMeetingPanelOpen(false)
        if ((narrowQuery.matches || panelState.fullscreen) && pollPanelOpen) setPollPanelOpen(false)
    }
    // V1.9.238 -- only when the voting panel is closed (it opens itself for a new ballot on a wide screen); on a narrow screen the Sitzung sheet yields
    openVotingPanelFromMeeting = {
        if (!panelState.votingVisible()) {
            yieldMeetingSheet()
            panelState = conferencePanelReduce(current = panelState, event = ConferencePanelEvent.VotingToggled)
            applyPanelVisibility()
        }
        voteController?.refreshNow()
    }
    rosterToggleButton.onClick {
        yieldMeetingSheet()
        panelState = conferencePanelReduce(current = panelState, event = ConferencePanelEvent.RosterToggled)
        applyPanelVisibility()
    }
    chatToggleButton.onClick {
        yieldMeetingSheet()
        panelState = conferencePanelReduce(current = panelState, event = ConferencePanelEvent.ChatToggled)
        applyPanelVisibility()
    }
    votingToggle?.button?.onClick {
        yieldMeetingSheet()
        panelState = conferencePanelReduce(current = panelState, event = ConferencePanelEvent.VotingToggled)
        applyPanelVisibility()
        // a fresh look when the member opens the panel
        if (panelState.votingVisible()) voteController?.refreshNow()
    }
    // V1.2.10 -- "Mehr"-Blatt.
    moreToggleButton.onClick {
        panelState = conferencePanelReduce(current = panelState, event = ConferencePanelEvent.MoreToggled)
        applyPanelVisibility()
    }
    // V1.9.184 -- the gear: the settings panel (devices); opens and closes like "Mehr" (a second click, or "Mehr", closes it).
    settingsButton.onClick {
        panelState = conferencePanelReduce(current = panelState, event = ConferencePanelEvent.SettingsToggled)
        applyPanelVisibility()
    }
    fullscreenButton?.onClick {
        val el = callPanel.getElement() ?: return@onClick
        AppScope.launch {
            try {
                if (currentFullscreenElement() == null) {
                    requestFullscreenOn(el).await()
                } else {
                    exitBrowserFullscreen().await()
                }
                // Kein Zustands-Update hier -- fullscreenChangeListener ist die alleinige Quelle (D5).
            } catch (e: Throwable) {
                notifyError(tr("Vollbildmodus wurde vom Browser abgelehnt."))
            }
        }
    }
    // Review fix: `whiteboardToggleButton` is `null` inside a breakout call -- see its own
    // construction comment above -- so this wiring is a no-op there and the panel stays hidden.
    whiteboardToggleButton?.onClick {
        whiteboardOpen = !whiteboardOpen
        if (whiteboardOpen) whiteboardPanel.show() else whiteboardPanel.hide()
    }
    // Review fix: `notesToggleButton` is `null` inside a breakout call -- see its own construction
    // comment above -- so this wiring is a no-op there and the panel stays hidden.
    notesToggleButton?.onClick {
        notesOpen = !notesOpen
        if (notesOpen) notesPanel.show() else notesPanel.hide()
    }

    fun sendChatMessage() {
        val text = chatComposer.value.trim()
        if (text.isBlank()) return
        val ownMessage =
            ConferenceChatMessage(
                senderMemberId = joinToken.identity,
                senderDisplayName = joinToken.displayName,
                text = text,
                sentAtEpochMs = Clock.System.now().toEpochMilliseconds(),
            )
        chatComposer.clear()
        AppScope.launch {
            // LiveKit never echoes a locally published data message back to its own sender (see
            // LiveKitRoomSession KDoc "Chat trust boundary") -- this screen renders its own outgoing
            // line immediately, rather than waiting for onChat.
            guarded { session.sendChat(ownMessage) }
            appendChatLine(gettext("Sie"), text, isOwn = true)
        }
    }
    sendChatAction = { sendChatMessage() }

    // V1.0 Videokonferenzen, Wave 6 -- "Zurück zum Hauptraum", only present inside a breakout call
    // (see [backToMainButton]'s own declaration). Deliberately calls `returnToMainRoom` BEFORE
    // `session.disconnect()`: closing the DB assignment row first means that even if
    // `session.disconnect()`'s own `RoomEvent.Disconnected` still somehow fires and reaches the
    // (already-`Ended`, so ignored per `onDisconnected`'s own guard) `transition(UserLeft)` state,
    // there is no ambiguity window -- and a concurrent moderator `recallAll` racing this exact
    // moment just finds nothing left to recall for this member (harmless either order). Bypasses
    // `onDisconnected`'s resolution ambiguity entirely, same as `leaveButton`'s pre-existing flow
    // always has -- a direct, deliberate client-initiated transition, not something this screen
    // needs to ask the server "what does this mean" about.
    backToMainButton?.onClick {
        // V1.9.25: this disconnects too -- not with a receipt on screen
        if (ConferenceReceiptGate.blocksUnload) return@onClick
        leaving = true
        backToMainButton.disabled = true
        transition(ConferenceConnectionEvent.UserLeft)
        AppScope.launch {
            // Non-null by construction -- backToMainButton only exists (see its own declaration)
            // when `target is ConferenceCallTarget.BreakoutRoom`, which is exactly when
            // `breakoutRoomId` was assigned non-null too.
            guarded { rpcService<IConferenceBreakoutService>().returnToMainRoom(breakoutRoomId!!) }
            // Audit-Befund B1: ZUERST trennen (das stoppt Kamera/Mikrofon und zerstört den Prozessor),
            // danach aufräumen -- siehe `disposeBackgroundEffects`.
            guarded { session.disconnect() }
            disposeBackgroundEffects()
            val mainToken = guarded { rpcService<IConferenceBreakoutService>().rejoinMainRoomToken(room.id) }
            setActiveSession(null)
            if (mainToken != null) {
                // V1.2.9, review fix -- same direct-re-entry cleanup as `onDisconnected`'s
                // `Breakout`/`Main` branches above; this button is the third and last direct
                // `enterCall(...)` re-entry point that bypasses `returnToLobby`.
                cleanupFullscreen()
                if (!ConferenceDock.isCurrent(dockGeneration)) return@launch
                // "Back to the main room" is a deliberate move inside the call: microphone and camera stay as the person had them
                ConferenceDock.dispatch(DockEvent.ReEntered)
                enterCall(
                    ConferenceCallTarget.MainRoom(room),
                    mainToken,
                    lobbyPanel,
                    callPanel,
                    setActiveSession,
                    rejoinGuard,
                    onReturnedToLobby,
                    conferenceInitialDevices(ConferenceDock.lastDeviceIntent),
                )
            } else {
                returnToLobby(
                    callPanel = callPanel,
                    lobbyPanel = lobbyPanel,
                    setActiveSession = setActiveSession,
                    onReturnedToLobby = onReturnedToLobby,
                    originalTitle = baseDocumentTitle,
                    dockOutcome = DockStopReason.ENDED,
                    onBeforeReturn = ::cleanupFullscreen,
                )
            }
        }
    }

    // Wave 6: `room.id` here is ALWAYS the PARENT room's id (see `room`'s own alias declaration at
    // the top of this function) -- inside a breakout call this button is relabeled "Besprechung ganz
    // verlassen" (see its own declaration) but its RPC target is unchanged: leaving the breakout
    // room's own LiveKit connection plus leaving the PARENT meeting's `conference_participation`
    // record, exactly like leaving from Main always has.
    // V1.9.70: the same flow serves the button of the view and the "Verlassen" of the dock's mini bar.
    fun performLeave() {
        // V1.9.25: the receipt of a secret ballot exists only on this screen -- leaving would lose it
        if (ConferenceReceiptGate.blocksUnload) return
        leaving = true
        leaveButton.disabled = true
        transition(ConferenceConnectionEvent.UserLeft)
        speakingMark.clear()
        stopSpeakingTick()
        AppScope.launch {
            // Audit-Befund B1: Trennen zuerst, Hintergrundeffekt-Aufräumen danach (siehe
            // `disposeBackgroundEffects`) -- nie umgekehrt, sonst sendet die Kamera weiter.
            guarded { session.disconnect() }
            disposeBackgroundEffects()
            guarded { rpcService<IConferenceService>().leaveRoom(room.id) }
            setActiveSession(null)
            returnToLobby(
                callPanel = callPanel,
                lobbyPanel = lobbyPanel,
                setActiveSession = setActiveSession,
                onReturnedToLobby = onReturnedToLobby,
                originalTitle = baseDocumentTitle,
                onBeforeReturn = ::cleanupFullscreen,
            )
        }
    }
    leaveButton.onClick { performLeave() }
    eventConsentLeaveRef = { performLeave() }

    // V1.9.72 -- re-entry guard: while the dialog is open (or still fading out) a second trigger (autorepeat, double click, the twin AND
    // the primary) opens no second dialog. `ConfirmOnce` inside the dialog guards the other thing: a second click on "Für alle beenden".
    val endDialogGuard = EndRoomDialogGuard()
    endForAllClick = click@{
        if (ConferenceReceiptGate.blocksUnload) return@click
        if (leaving) return@click
        endDialogGuard.show(
            roomTitle = roomTitle,
            // Bootstrap does not hand the focus back: without this a keyboard user lands on <body> after "Abbrechen" / Escape.
            onClosedWithoutConfirm = {
                if (ConferenceControlSlot.END_FOR_ALL in overflow.moved()) {
                    moreToggleButton.getElement()?.focus()
                } else {
                    endButton?.getElement()?.focus()
                }
            },
        ) {
            leaving = true
            endButton?.disabled = true
            endTwin?.disabled = true
            transition(ConferenceConnectionEvent.UserLeft)
            speakingMark.clear()
            stopSpeakingTick()
            AppScope.launch {
                // Audit-Befund B1: Trennen zuerst, Hintergrundeffekt-Aufräumen danach.
                guarded { session.disconnect() }
                disposeBackgroundEffects()
                val result = guarded { rpcService<IConferenceService>().endRoom(room.id) }
                if (result != null) {
                    notifySuccess(gettext("Besprechung \"%1\" wurde für alle beendet.", result.title))
                }
                setActiveSession(null)
                returnToLobby(
                    callPanel = callPanel,
                    lobbyPanel = lobbyPanel,
                    setActiveSession = setActiveSession,
                    onReturnedToLobby = onReturnedToLobby,
                    originalTitle = baseDocumentTitle,
                    onBeforeReturn = ::cleanupFullscreen,
                )
            }
        }
    }

    // V1.9.70 -- the dock's only handle on this call. Registered last, when every function it calls exists. A re-entry (breakout, recall,
    // resume) runs a NEW `enterCall` that registers itself and thereby replaces this one.
    val dockLeave: () -> Unit = { performLeave() }
    val dockToggleMic: () -> Unit = { toggleMic() }
    val dockToggleCamera: () -> Unit = { toggleCamera() }
    val dockToggleScreenShare: () -> Unit = { toggleScreenShare() }
    // V1.9.71 -- what the floating window may show: ready-made strings and the elements it lends, no names of its own.
    val dockFloatMedia: () -> List<FloatMediaSource> = {
        buildList {
            activeScreenShare?.let { (identity, _) ->
                val stage = shareTile?.mediaSlot
                if (stage != null) {
                    add(
                        FloatMediaSource(
                            key = "share:$identity",
                            label = activeScreenShareLabel,
                            isLocal = false,
                            isScreenShare = true,
                            video = activeScreenShareVideo,
                            home = stage,
                            lastSpokeAtMs = 0L,
                            setQuality = null,
                            speakingMarked = false,
                        ),
                    )
                }
            }
            for (entry in tiles.values) {
                val publication = if (entry.isLocal) null else remoteCameraPublications[entry.identity]
                add(
                    FloatMediaSource(
                        key = "tile:${entry.identity}",
                        label = tileLabel(entry),
                        isLocal = entry.isLocal,
                        isScreenShare = false,
                        video = entry.video,
                        home = entry.mediaSlot,
                        lastSpokeAtMs = lastSpokeAtMs[entry.identity] ?: 0L,
                        speakingMarked = speakingMark.isMarked(entry.identity, Clock.System.now().toEpochMilliseconds()),
                        handRaised = handController?.order?.contains(entry.identity) == true,
                        setQuality = publication?.let { pub -> { quality: Int -> requestRemoteVideoQuality(pub, quality) } },
                    ),
                )
            }
        }
    }
    ConferenceDock.register(
        object : DockableSession {
            override val kind = DockSessionKind.CONFERENCE

            override fun attach() {
                // the view is shown again: videos that were paused while it was hidden play on, the bar re-measures its width
                window.setTimeout({ callPanel.getElement()?.let { el -> resumeStalledVideos(el) } }, 0)
                window.setTimeout({ overflow.recompute() }, 0)
                window.setTimeout({ overflow.recompute() }, 150)
            }

            override fun detach() {
                // browser fullscreen of a hidden view would leave the person in a black page; dialogs of the call must not hover over
                // an unrelated page. Deliberately NOT `cleanupFullscreen()`: that also stops the ballot poll and the bar's observers.
                if (currentFullscreenElement() != null) runCatching { exitBrowserFullscreen() }
                closeOpenConferenceDialogs()
            }

            override fun leave() = dockLeave()

            override fun floatMedia(): List<FloatMediaSource> = dockFloatMedia()

            override fun floatPreferredKey(): String? = lastViewLayout?.let(viewController::floatPreferredKey)

            override suspend fun terminate(reason: DockTerminateReason) {
                // hard, no question, no `leaveRoom` (the participation of the member may be alive on another device)
                leaving = true
                transition(ConferenceConnectionEvent.UserLeft)
                speakingMark.clear()
                stopSpeakingTick()
                runCatching { session.disconnect() }
                disposeBackgroundEffects()
                setActiveSession(null)
                cleanupFullscreen()
            }

            override fun toggleMic() = dockToggleMic()

            override fun toggleCamera() = dockToggleCamera()

            override fun stopScreenShare() {
                if (screenShareEnabled) dockToggleScreenShare()
            }
        },
    )
}

/** V1.9.70 -- closes every open dialog by its own close button (the dock hides the view while a dialog of the call may be open). */
private fun closeOpenConferenceDialogs() {
    val closeButtons = document.querySelectorAll(".modal.show .btn-close")
    for (index in 0 until closeButtons.length) (closeButtons.item(index) as? HTMLElement)?.click()
}

/** V1.9.25 -- a CSS class on a KVision widget, on or off (both calls are idempotent). */
private fun Widget.toggleCssClass(
    name: String,
    on: Boolean,
) {
    if (on) addCssClass(name) else removeCssClass(name)
}

/**
 * `Widget.setAttribute` re-renders the widget on EVERY call, also when the value is unchanged. `applyPanelVisibility` runs on
 * every panel-state change and in the 1-second controls auto-hide loop, so an unguarded `aria-pressed` write cost a needless
 * root patch per tick (audit fix). Only a real change is written.
 */
private fun Widget.setAttributeIfChanged(
    name: String,
    value: String,
) {
    if (getAttribute(name) != value) setAttribute(name, value)
}

/**
 * Bug found via live browser testing of V1.2.10 (real Chrome, mobile-width emulation): `tr()`
 * unconditionally wraps its result in an internal `"###KvI18nS###"` marker (confirmed by
 * decompiling KVision 9.6.0's compiled JS -- the marker is stripped and resolved against the
 * active language catalog only inside KVision's OWN snabbdom vnode-patch cycle, e.g. when a
 * KVision widget property like [io.kvision.core.Widget.title] is set). Writing a `tr(...)` result
 * straight into a RAW DOM attribute via `getElement()`/`addAfterInsertHook` -- as
 * [setStaticA11yLabel] and the mic/camera state functions below do, because `title`/`aria-label`/
 * `data-label` need to be set together and KVision's `Widget.title` alone cannot carry
 * `aria-label`/`data-label` -- bypasses that patch cycle entirely, so the raw marker leaks
 * verbatim into the rendered `title`/`aria-label` (e.g. a screen reader announcing literally
 * "###KvI18nS###Mikrofon einschalten"). Stripping the known marker prefix defensively is a no-op
 * for any already-resolved string (`removePrefix` on a non-matching prefix is a no-op), so this is
 * safe to apply unconditionally rather than only when the leak is suspected.
 */

private fun resolvedA11yText(text: String): String = text.removePrefix("###KvI18nS###")

/** V1.2.10 -- sets `title`/`aria-label`/`data-label` on a button whose accessible text NEVER
 * changes after construction (e.g. `leaveButton`, `moreToggleButton`) -- the same "set once, via
 * `addAfterInsertHook` if the element does not exist yet" idiom `ConferenceWhiteboardController.kt`
 * and this file's own `fullscreenButton` wiring already use, so a caller here never has to hand-roll
 * the `getElement() ?: addAfterInsertHook { ... }` fallback itself. `data-label` feeds
 * `theme.css`'s `.lapis-conference-controls-row .btn::after{content:attr(data-label)}` (the
 * under-icon text shown at >=768px); it is harmless-but-unused on buttons living in `.lapis-
 * conference-more-sheet`, which render real KVision button text instead. */
internal fun Button.setStaticA11yLabel(label: String) {
    val resolved = resolvedA11yText(label)
    getElement()?.let { el ->
        el.title = resolved
        el.setAttribute("aria-label", resolved)
        el.setAttribute("data-label", resolved)
    } ?: addAfterInsertHook { vnode ->
        (vnode.elm as? HTMLElement)?.apply {
            title = resolved
            setAttribute("aria-label", resolved)
            setAttribute("data-label", resolved)
        }
    }
}

/**
 * Bug fix (live user report, GitHub #1 follow-up): [updateChatToggleBadge]/[updateRosterToggleBadge]
 * wrote a raw `tr(...)`/`gettext(...)` result straight into `title`/`aria-label` via a bare
 * `getElement()?.let { ... }` -- no [resolvedA11yText] strip (so a zero-count `tr("Chat")`/
 * `tr("Teilnehmende")` leaked `"###KvI18nS###"` verbatim into the accessible name) and no
 * `addAfterInsertHook` fallback (so the very first call, before the button's real element exists,
 * silently set nothing, same class of bug [setStaticA11yLabel] already avoids). Same idiom as that
 * function, deliberately WITHOUT `data-label`: these two buttons carry a numeric `<span>` badge
 * (see `chatBadgeEl`/`rosterBadgeEl`) instead of under-icon text, so setting `data-label` would
 * make `theme.css`'s `.lapis-conference-controls-row .btn::after{content:attr(data-label)}` render
 * full label text alongside that badge -- a visible layout change this fix does not intend to make.
 */
private fun Button.setDynamicA11yTitle(label: String) {
    val resolved = resolvedA11yText(label)
    getElement()?.let { el ->
        el.title = resolved
        el.setAttribute("aria-label", resolved)
    } ?: addAfterInsertHook { vnode ->
        (vnode.elm as? HTMLElement)?.apply {
            title = resolved
            setAttribute("aria-label", resolved)
        }
    }
}

private fun clearElement(element: HTMLElement) {
    while (element.firstChild != null) {
        element.removeChild(element.firstChild!!)
    }
}

/**
 * @param originalTitle Wave 2 "Aufzeichnung" -- restores `document.title` on every path back to the
 *   Lobby. Necessary in addition to `onRecordingStatusChanged(false)`'s own reset (see that
 *   callback in [enterCall]) because disconnecting does not reliably fire a final
 *   `RecordingStatusChanged(false)` push -- `null` is only ever passed by a caller outside
 *   [enterCall], which does not exist today (kept nullable/defaulted so this function's contract
 *   does not silently assume every future caller is recording-aware).
 */
private fun returnToLobby(
    callPanel: SimplePanel,
    lobbyPanel: SimplePanel,
    setActiveSession: (LiveKitRoomSession?) -> Unit,
    onReturnedToLobby: () -> Unit,
    originalTitle: String? = null,
    // V1.2.9 Vollbildmodus, D6 -- Aufräumen VOR dem Verlassen (z. B. `cleanupFullscreen`), damit die
    // Lobby nach dem Verlassen nie im Browser-Vollbild verbleibt und der fullscreenchange-Listener
    // dieses Calls nicht über den Lobby-Wechsel hinaus lebt.
    onBeforeReturn: () -> Unit = {},
    // V1.9.70: why the call ended when the person did NOT end it (`null` = a deliberate leave / "end for all" / "to overview"). Only matters
    // while the view is undocked: the mini bar then turns into the end message instead of the lobby appearing nowhere.
    dockOutcome: DockStopReason? = null,
) {
    onBeforeReturn()
    setActiveSession(null)
    callPanel.removeAll()
    val showLobby = ConferenceLobbyPort.current
    if (ConferenceDock.isAttached && showLobby != null) {
        callPanel.hide()
        if (originalTitle != null) document.title = originalTitle
        showLobby()
        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
    } else if (dockOutcome == null) {
        // a deliberate leave from the mini bar: nothing left to show, no end message needed
        ConferenceDock.dispatch(DockEvent.Terminated(DockTerminateReason.LEAVE))
    } else {
        // undocked and ended on its own: the bar says so, no toast, and the tab title stays the one of the route that is shown
        ConferenceDock.dispatch(DockEvent.Stopped(dockOutcome))
    }
}

/** V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- what [enterCall]'s `onDisconnected` callback
 * should do next, resolved by [resolvePostDisconnectDestination]/[resolvePostDisconnectDestinationOf].
 * `internal`, not `private` -- [resolvePostDisconnectDestinationOf]'s own pure-core unit tests live in
 * a separate file (`ConferencePostDisconnectDestinationTest.kt`) and need to reference these cases. */
internal sealed class PostDisconnectDestination {
    data object Ended : PostDisconnectDestination()

    data class Breakout(
        val assignment: ConferenceBreakoutAssignmentDto,
        val parentRoom: ConferenceRoomDto,
    ) : PostDisconnectDestination()

    data class Main(
        val parentRoom: ConferenceRoomDto,
    ) : PostDisconnectDestination()
}

/**
 * V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- the SOLE place a "why did I just disconnect"
 * question is answered -- re-derives the truth from the server on every call rather than trusting
 * any local guess, exactly the "never trust a cached authorization/state flag" discipline this
 * codebase applies everywhere else (`requireModeratorOrPrivileged`, `listActiveRooms`' lazy
 * reconciliation). Covers FOUR causes with ONE mechanism: kicked, meeting ended, assigned to a
 * breakout room, recalled from one -- all indistinguishable at the raw LiveKit
 * `RoomEvent.Disconnected` layer, disambiguated here via two cheap RPC calls.
 *
 * [ConferenceRoomDto.active] `== false` catches both "moderator ended the whole meeting" and Wave 1's
 * own lazy-reconciliation timeout. A non-null [network.lapis.cloud.shared.domain.ConferenceBreakoutAssignmentDto]
 * catches "you were (re)assigned to a breakout room" -- reached whether the disconnect fired from Main
 * (first assignment) or from a DIFFERENT breakout room (re-assignment via `assignParticipants`). A
 * `null` assignment while the parent is still active catches "you were recalled" -- reached whenever
 * the *previous* target was a breakout room. This function does NOT itself distinguish "genuinely
 * kicked while in Main" from "a plain network hiccup LiveKit gave up retrying" -- both resolve to
 * [PostDisconnectDestination.Main] here; the CALLER's own `rejoinMainRoomToken` attempt is what tells
 * them apart in practice (a truly kicked/removed caller no longer holds an open
 * `conference_participation` row, so that call fails server-side and the caller's own `null`-result
 * fallback reaches [PostDisconnectDestination.Ended] exactly as before this wave). A caller merely
 * reconnecting after a transient drop gets a fresh token and rejoins automatically instead of being
 * dropped back to the Lobby -- a deliberate, welcome side effect of this wave's own mechanism, not
 * a scope creep bug. Since V1.9.69 that automatic re-join is bounded by [AutoRejoinGuard] (3 in 60 s) and
 * `DUPLICATE_IDENTITY` is excluded from it altogether (see [decideAfterDisconnect]).
 */
private suspend fun resolvePostDisconnectDestination(knownRoom: ConferenceRoomDto): PostDisconnectDestination {
    val parentRoomId = knownRoom.id
    // V1.9.126: `getRoom` is ACTIVE-only. For a non-member (GUEST/FRIEND) it would answer Forbidden after EVERY transient drop (error
    // toast + a wrongly "ended" meeting). The room handed in (synthesized at the join) is used instead; "ended / removed" is then
    // detected by the caller's `rejoinMainRoomToken` failing, exactly as the KDoc above describes for a kicked caller.
    val parentRoom =
        if (conferenceRoomLookupAfterDisconnectAllowed(AppState.session)) {
            guarded { rpcService<IConferenceService>().getRoom(parentRoomId) }
        } else {
            knownRoom
        }
    val assignment = guarded { rpcService<IConferenceBreakoutService>().getMyBreakoutAssignment(parentRoomId) }?.singleOrNull()
    return resolvePostDisconnectDestinationOf(parentRoom, assignment)
}

/** V1.9.126: `getRoom` is ACTIVE-only -- a non-member (GUEST/FRIEND) must not ask for it after a disconnect. */
internal fun conferenceRoomLookupAfterDisconnectAllowed(session: SessionInfoDto?): Boolean = !isConferenceNonMember(session)

/**
 * Pure branch logic behind [resolvePostDisconnectDestination], split out so it is unit-testable
 * without mocking the RPC layer -- same "pure core, thin RPC-touching wrapper" split this file
 * already establishes for [conferenceConnectionReduce]/`computeConferenceViewLayout`/
 * [conferenceStreamNeedsPoll]. [parentRoom] is `null` iff the `getRoom` call itself failed (network
 * error or the room no longer exists) -- treated the same as an inactive room. See
 * [resolvePostDisconnectDestination] KDoc for the full four-cause disambiguation this implements.
 */
internal fun resolvePostDisconnectDestinationOf(
    parentRoom: ConferenceRoomDto?,
    assignment: ConferenceBreakoutAssignmentDto?,
): PostDisconnectDestination =
    when {
        parentRoom == null || !parentRoom.active -> PostDisconnectDestination.Ended
        assignment != null -> PostDisconnectDestination.Breakout(assignment, parentRoom)
        else -> PostDisconnectDestination.Main(parentRoom)
    }

/** Rule 3 (irreversible action -> bespoke confirm modal): matches `AuctionScreen.kt`'s own
 * `auctionDisableConfirmDialog` tier -- danger-framed, states the concrete consequence in plain
 * language (design review D6's "Diese Besprechung wird für alle Teilnehmenden beendet. Fortfahren?"
 * copy).
 *
 * V1.9.72 -- since "Für alle beenden" sits next to "Verlassen" this dialog IS the slip protection, so it is hardened:
 * - the keyboard focus starts on "Abbrechen" (Enter / Space right after opening cancel); the confirming button never gets the focus
 *   or an `autofocus`;
 * - [ConfirmOnce] fires [onConfirm] at most once (double click, fast second click while the modal fades out);
 * - Escape and a click on the backdrop are Bootstrap's defaults (they close without confirming) and stay that way;
 * - nothing but a click on the confirming button reaches [onConfirm].
 * [onClosedWithoutConfirm] runs when the dialog is gone without a confirmation (focus return), [onClosed] after every close. */
internal fun endRoomConfirmDialog(
    roomTitle: String,
    onClosedWithoutConfirm: () -> Unit = {},
    onClosed: () -> Unit = {},
    onConfirm: () -> Unit,
): Modal {
    val modal = Modal(caption = tr("Besprechung für alle beenden"))
    modal.div(tr("Diese Besprechung wird für alle Teilnehmenden beendet. Fortfahren?")) { addCssClasses("fw-bold text-danger") }
    modal.div(gettext("\"%1\" wird sofort geschlossen -- alle Verbindungen werden getrennt.", roomTitle)) {
        addCssClasses("text-muted small")
    }
    var confirmed = false
    var closeReported = false
    val cancelButton = newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } }
    modal.addButton(cancelButton)
    val once = ConfirmOnce()
    val confirmButton = newActionButton(ActionIcon.END_FOR_ALL, tr("Für alle beenden"), ButtonStyle.DANGER)
    confirmButton.onClick {
        once.run(confirmButton) {
            confirmed = true
            modal.hide()
            onConfirm()
        }
    }
    modal.addButton(confirmButton)
    // Two moments for the focus, because Bootstrap decides the first (see `confirmDialog`): idempotent, both only focus "Abbrechen".
    modal.addAfterInsertHook { vnode ->
        val element = vnode.elm as? HTMLElement ?: return@addAfterInsertHook
        element.addEventListener("shown.bs.modal", { cancelButton.getElement()?.focus() })
        element.addEventListener(
            "hidden.bs.modal",
            {
                // Bootstrap may dispatch the event more than once (its own jQuery trigger plus the native one): report the close once.
                if (!closeReported) {
                    closeReported = true
                    if (!confirmed) onClosedWithoutConfirm()
                    onClosed()
                }
            },
        )
        window.setTimeout({ cancelButton.getElement()?.focus() }, 0)
    }
    modal.show()
    return modal
}

/**
 * V1.9.72 -- the re-entry guard of [endRoomConfirmDialog]: while a dialog is open (or still fading out) [show] opens no second one
 * (autorepeat of Enter on the control, a double click, the primary control AND its twin). It is released by the dialog's own `hidden`
 * event, whichever way the dialog was closed.
 */
internal class EndRoomDialogGuard {
    var open: Boolean = false
        private set
    private var current: Modal? = null

    /** Opens the dialog and returns it, or returns `null` (nothing opened) while one is already open. */
    fun show(
        roomTitle: String,
        onClosedWithoutConfirm: () -> Unit = {},
        onConfirm: () -> Unit,
    ): Modal? {
        // A dialog whose element was torn out of the document never fires `hidden`: do not stay locked forever because of it.
        val element = current?.getElement()
        if (open && !(element != null && !element.isConnected)) return null
        open = true
        return endRoomConfirmDialog(
            roomTitle = roomTitle,
            onClosedWithoutConfirm = onClosedWithoutConfirm,
            onClosed = { open = false },
            onConfirm = onConfirm,
        ).also { current = it }
    }
}

/** Design review D9: removing a participant is an action taken against another person without their
 * consent -- not the heavy end-room dialog, but not a silent one-click either. Lighter framing than
 * [endRoomConfirmDialog] (no danger-red body text), still a genuine confirm step. */
private fun removeParticipantConfirmDialog(
    displayName: String,
    onConfirm: () -> Unit,
) {
    val modal = Modal(caption = tr("Teilnehmer entfernen"))
    modal.div(gettext("\"%1\" aus der Besprechung entfernen?", displayName)) { addCssClass("fw-bold") }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        newActionButton(ActionIcon.REMOVE, tr("Entfernen"), ButtonStyle.DANGER).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

/**
 * Design review D7 -- matches the LITERAL `PostalMailScreen.postalDispatchConfirmDialog` bar: a
 * named primary button (never "OK"/"Bestätigen"), body copy stating both facts a moderator needs
 * before committing (irreversibility once people have spoken, immediate room-wide visibility), and
 * the [DocumentAccessLevel] select carries its own explanatory line so the BOARD_ONLY default's
 * consequence is legible AT THE MOMENT of the choice, not discovered weeks later. [onConfirm]
 * receives the chosen access level; cancelling calls nothing.
 */
internal fun startRecordingConfirmDialog(
    eventCapture: ConferenceEventCaptureState = ConferenceEventCaptureState.NONE,
    participantOptions: List<Pair<String, String>> = emptyList(),
    defaultLayout: ConferenceRecordingLayout = ConferenceRecordingLayout.GRID,
    selfIdentity: String? = null,
    onConfirm: (DocumentAccessLevel, ConferenceRecordingLayout, String?) -> Unit,
) {
    val modal = Modal(caption = tr("Aufzeichnung starten"))
    modal.div(
        tr("Diese Aufzeichnung kann NICHT rückgängig gemacht werden, sobald Teilnehmende gesprochen haben."),
    ) { addCssClasses("fw-bold text-danger") }
    modal.div(
        tr(
            "Alle aktuell anwesenden Teilnehmenden sehen sofort, dass aufgezeichnet wird -- unabhängig " +
                "davon, wer die Aufzeichnung startet.",
        ),
    ) { addCssClasses("small mb-2") }
    // V1.9.294: the layout of the video. "Einzelne Person" is only offered when there is somebody to choose.
    val layoutOptions =
        ConferenceRecordingLayout.entries
            .filter { it != ConferenceRecordingLayout.SINGLE_PARTICIPANT || participantOptions.isNotEmpty() }
            .map { it.name to conferenceRecordingLayoutLabel(it) }
    val startLayout = if (layoutOptions.any { it.first == defaultLayout.name }) defaultLayout else ConferenceRecordingLayout.GRID
    val layoutSelect = modal.select(options = layoutOptions, value = startLayout.name, label = tr("Layout"))
    val participantSelect =
        modal.searchableSelect(
            options = participantOptions,
            value = selfIdentity?.takeIf { id -> participantOptions.any { it.first == id } },
            label = tr("Person"),
        )
    val participantHint =
        modal.div(
            tr(
                "Die Aufzeichnung zeigt nur diese Person und geteilte Bildschirme. Zu hören sind alle. " +
                    "Ist ihre Kamera aus, bleibt das Bild leer.",
            ),
        ) { addCssClasses("text-muted small mb-2") }
    val layoutErrorBox = modal.div("") { addCssClasses("text-danger small mb-2") }
    layoutErrorBox.hide()

    fun updatePersonVisibility() {
        layoutErrorBox.hide()
        if (layoutSelect.value == ConferenceRecordingLayout.SINGLE_PARTICIPANT.name) {
            participantSelect.show()
            participantHint.show()
        } else {
            participantSelect.hide()
            participantHint.hide()
        }
    }
    updatePersonVisibility()
    layoutSelect.subscribe { updatePersonVisibility() }
    // V1.9.158: an option that cannot work here is not offered (an event recording is for the board / administration only).
    val accessOptions = conferenceRecordingAccessOptions(eventCapture).map { it.name to conferenceRecordingAccessLevelLabel(it) }
    val accessSelect =
        modal.select(options = accessOptions, value = DocumentAccessLevel.BOARD_ONLY.name, label = tr("Zugriffsebene"))
    val accessHintText =
        if (eventCapture == ConferenceEventCaptureState.NONE) {
            tr(
                "Bei \"Vorstand\" können anwesende Mitglieder, die nicht dem Vorstand angehören, die " +
                    "Aufzeichnung später NICHT ansehen -- wählen Sie \"Mitglieder\", wenn die Aufnahme allen " +
                    "Teilnehmenden zugänglich sein soll.",
            )
        } else {
            tr(
                "Die Aufzeichnung einer Veranstaltung ist nur für den Vorstand oder die Administration bestimmt, " +
                    "weil darauf Personen zu sehen sind, die keinem größeren Kreis zugestimmt haben.",
            )
        }
    val accessHint = modal.div(accessHintText) { addCssClasses("text-muted small mb-2") }
    accessHint.id = RECORDING_ACCESS_HINT_ID
    accessSelect.setAttribute("aria-describedby", RECORDING_ACCESS_HINT_ID)
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Aufzeichnung jetzt starten"), style = ButtonStyle.WARNING).apply {
            onClick {
                val level = accessSelect.value?.let { DocumentAccessLevel.valueOf(it) } ?: DocumentAccessLevel.BOARD_ONLY
                val layout = layoutSelect.value?.let { ConferenceRecordingLayout.valueOf(it) } ?: ConferenceRecordingLayout.GRID
                val person = if (layout == ConferenceRecordingLayout.SINGLE_PARTICIPANT) participantSelect.value else null
                if (layout == ConferenceRecordingLayout.SINGLE_PARTICIPANT && person.isNullOrBlank()) {
                    layoutErrorBox.content = tr("Bitte eine Person für \"Einzelne Person\" auswählen.")
                    layoutErrorBox.show()
                    return@onClick
                }
                modal.hide()
                onConfirm(level, layout, person)
            }
        },
    )
    modal.show()
}

private const val RECORDING_ACCESS_HINT_ID = "recording-access-hint"

/**
 * Design review D8 -- "lighter but real": stopping is not destructive by itself, but it IS the
 * irreversible trigger into composition (bounded `compose_attempts`, raw-file deletion on success).
 * Matches [removeParticipantConfirmDialog]'s tier (no danger-red body text), not
 * [endRoomConfirmDialog]'s full weight -- still a genuine confirm step, never a bare single click.
 */
private fun stopRecordingConfirmDialog(onConfirm: () -> Unit) {
    val modal = Modal(caption = tr("Aufzeichnung beenden"))
    modal.div(
        tr("Die Aufzeichnung wird beendet und danach automatisch zu einer Videodatei zusammengeführt."),
    ) { addCssClass("fw-bold") }
    modal.div(
        tr(
            "Dieser Vorgang lässt sich nicht wiederholen -- schlägt er fehl, bleiben die Rohaufnahmen " +
                "erhalten und ein Administrator kann helfen.",
        ),
    ) { addCssClasses("text-muted small") }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Aufzeichnung beenden"), style = ButtonStyle.DANGER).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

// ================================================================================================
// Wave 9 "Stream-Pause bei geheimen Abstimmungen" -- dialogs.
// ================================================================================================

/**
 * [meetingBindingRow]'s "Sitzung zuordnen" dialog -- a plain single-select list, same shape as
 * [breakoutCreateDialog]/[startStreamDialog]'s own "one control, one confirm button" modals. Options
 * are pre-loaded by the caller (`listMeetings(status = MeetingStatus.PLANNED)`, empty already
 * special-cased before this dialog is ever opened), so this function never itself hits the network.
 * Label mirrors `MotionsScreen.kt`'s own `renderScheduleForm` meeting-select precedent
 * (`"%1 (%2)"` title + `scheduledAt`) rather than inventing a new format.
 */
private fun assignMeetingDialog(
    meetings: List<MeetingDto>,
    onConfirm: (meetingId: String) -> Unit,
) {
    val modal = Modal(caption = tr("Sitzung zuordnen"))
    val meetingOptions = meetings.map { it.id to gettext("%1 (%2)", it.title, formatDateTime(it.scheduledAt)) }
    val meetingSelect = modal.select(options = meetingOptions, value = meetings.first().id, label = tr("Sitzung"))
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Zuordnen"), style = ButtonStyle.PRIMARY).apply {
            onClick {
                val selected = meetingSelect.value ?: return@onClick
                modal.hide()
                onConfirm(selected)
            }
        },
    )
    modal.show()
}

// ================================================================================================
// Wave 6 "Breakout-Räume" -- dialogs. Design review verdicts, locked copy.
// ================================================================================================

/**
 * Design review verdict #1/#2 -- one number input (default 2, capped at [MAX_BREAKOUT_ROOMS_CLIENT]),
 * primary button "Räume erstellen und verteilen" (never "OK"), auto-distribute-evenly as the only V1
 * action inside the modal (manual override happens afterward via the roster, see
 * `refreshRoster`'s own per-row select). [mediaActive] gates the disclosure line -- shown ONLY if a
 * recording/stream is currently active on the main room at the moment the dialog opens, per the
 * "invisible when not relevant" posture [refreshRecordingState]/[refreshStreamState] already apply
 * elsewhere in this file.
 */
private fun breakoutCreateDialog(
    mediaActive: Boolean,
    onConfirm: (roomCount: Int) -> Unit,
) {
    val modal = Modal(caption = tr("Breakout-Räume erstellen"))
    if (mediaActive) {
        modal.div(
            tr("Die laufende Aufzeichnung/der Live-Stream im Hauptraum erfasst kein Audio/Video in Breakout-Räumen."),
        ) { addCssClasses("text-muted small") }
    }
    val countInput = modal.text(value = "2", label = tr("Anzahl der Breakout-Räume"))
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Räume erstellen und verteilen"), style = ButtonStyle.PRIMARY).apply {
            onClick {
                val count =
                    countInput.value
                        .orEmpty()
                        .trim()
                        .toIntOrNull()
                if (count == null || count !in 1..MAX_BREAKOUT_ROOMS_CLIENT) {
                    notifyError(gettext("Bitte eine Zahl zwischen 1 und %1 angeben.", MAX_BREAKOUT_ROOMS_CLIENT))
                    return@onClick
                }
                modal.hide()
                onConfirm(count)
            }
        },
    )
    modal.show()
}

/**
 * Design review verdict #3 -- one tier below [endRoomConfirmDialog] (recall abruptly interrupts up
 * to [MAX_BREAKOUT_ROOMS_CLIENT] concurrent conversations, so NOT zero-friction, but it is fully
 * reversible and nobody leaves the meeting, so it does not deserve `endRoom`'s danger-red "cannot be
 * undone" framing) -- no `text-danger` body text, primary button "Alle zurückholen" (never
 * "Bestätigen"), [ButtonStyle.WARNING] (matches [stopStreamConfirmDialog]-tier "disruptive but
 * expected", one step below [ButtonStyle.OUTLINEDANGER]/[ButtonStyle.DANGER]).
 */
private fun breakoutRecallConfirmDialog(onConfirm: () -> Unit) {
    val modal = Modal(caption = tr("Alle zurückholen"))
    modal.div(
        tr("Alle Teilnehmenden werden sofort aus ihren Breakout-Räumen in den Hauptraum zurückgeholt."),
    ) { addCssClass("fw-bold") }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Alle zurückholen"), style = ButtonStyle.WARNING).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

// ================================================================================================
// Wave 3 "Externes Streaming" -- confirm dialogs. D5: every one of these restates the NOUN it acts
// on ("Stream **beenden**?"), never a bare "Wirklich beenden?" -- so a moderator tabbing through
// them (sighted or via screen reader) can never confuse which of "Stream"/"Aufzeichnung"/
// "Besprechung" a given dialog is about to act on.
// ================================================================================================

/**
 * D2 (Norman/Tesler/Forstall) -- NO re-typing. The destination checklist IS the confirm surface:
 * [summaryBox] names the SELECTED destinations by [ConferenceStreamTargetDto.label] (never url/key
 * -- this DTO carries neither) and restates irrevocability in plain German as the selection changes
 * ([conferenceStreamStartSummary]); the primary button reads "Jetzt live gehen", never "OK"/
 * "Bestätigen" -- the label itself is the last line of defense against a misclick. The secret-ballot
 * Hinweis ([CONFERENCE_STREAM_SECRET_BALLOT_HINWEIS]) is static and unconditional, never implying a
 * protection that does not exist this wave (see [IConferenceStreamingService] KDoc "Out of scope").
 */
internal fun startStreamDialog(
    targets: List<ConferenceStreamTargetDto>,
    maxDestinations: Int,
    participantOptions: List<Pair<String, String>>,
    defaultLayout: ConferenceStreamLayout = ConferenceStreamLayout.GRID,
    onConfirm: (
        destinationIds: List<String>,
        layout: ConferenceStreamLayout,
        latencyMode: ConferenceStreamLatencyMode,
        participantIdentity: String?,
        inputs: List<ConferenceStreamBroadcastInput>,
    ) -> Unit,
) {
    val modal = Modal(caption = tr("Live-Stream starten"))
    val summaryBox = modal.div(conferenceStreamStartSummary(emptyList())) { addCssClasses("fw-bold text-danger") }

    modal.div(gettext("Ziele auswählen (max. %1):", maxDestinations)) { addCssClasses("fw-bold mt-2") }
    val targetsPanel = modal.vPanel(spacing = 2)
    // V1.9.274: per target the key of THIS broadcast (per-broadcast destinations only) and the optional viewer address, both shown once the
    // target is ticked. The key fields are emptied on confirm, cancel and close; nothing of them is kept anywhere else.
    val keyInputsByTarget = mutableMapOf<ConferenceStreamTargetDto, BroadcastKeyInput>()
    val viewerInputsByTarget = mutableMapOf<ConferenceStreamTargetDto, Tag>()
    val detailPanelsByTarget = mutableMapOf<ConferenceStreamTargetDto, SimplePanel>()
    val checkboxesByTarget =
        targets.associateWith { target ->
            // Security audit follow-up (untrusted-text sanitization gaps): target.label is host-assigned free
            // text (same field sanitized via row.div(sanitizeUntrustedI18nText(target.label)) elsewhere in this
            // file) -- CheckBox.label reaches the same render path, sanitize the whole composed result.
            val platform = conferenceStreamPlatformLabel(target.platform)
            val checkboxLabel =
                when {
                    target.storedKeyMissing ->
                        gettext("%1 (%2) -- Schlüssel fehlt, bitte in den Stream-Zielen eintragen", target.label, platform)
                    target.keyKind == ConferenceStreamKeyKind.PER_BROADCAST ->
                        gettext("%1 (%2) -- braucht Schlüssel für diese Sendung", target.label, platform)
                    else -> gettext("%1 (%2)", target.label, platform)
                }
            val checkbox = targetsPanel.checkBox(label = sanitizeUntrustedI18nText(checkboxLabel))
            if (target.storedKeyMissing) checkbox.disabled = true
            val detail = targetsPanel.vPanel(spacing = 2) { addCssClasses("ms-4 mb-2") }
            detail.hide()
            if (target.keyKind == ConferenceStreamKeyKind.PER_BROADCAST && !target.storedKeyMissing) {
                keyInputsByTarget[target] =
                    BroadcastKeyInput(
                        labelText = tr("Stream-Schlüssel für diese Sendung"),
                        hintText = broadcastKeyHint(target.keyHint),
                    ).also { detail.add(it) }
            }
            val viewerDetails = Tag(TAG.DETAILS, className = "small")
            viewerDetails.add(Tag(TAG.SUMMARY, content = tr("Zuschauer-Adresse jetzt eintragen (optional)")))
            val viewerInput = Tag(TAG.INPUT, className = "form-control form-control-sm mt-1")
            viewerInput.setAttribute("type", "text")
            viewerInput.setAttribute("inputmode", "url")
            viewerInput.setAttribute("autocomplete", "off")
            viewerInput.setAttribute("aria-label", sanitizeUntrustedI18nText(gettext("Zuschauer-Adresse für %1", target.label)))
            viewerDetails.add(viewerInput)
            viewerDetails.add(Tag(TAG.DIV, content = tr(CONFERENCE_VIEWER_URL_HINT), className = "text-muted"))
            detail.add(viewerDetails)
            viewerInputsByTarget[target] = viewerInput
            detailPanelsByTarget[target] = detail
            checkbox
        }
    val selectionErrorBox =
        modal.div().apply {
            addCssClasses("text-danger small")
            hide()
        }

    fun selectedTargets(): List<ConferenceStreamTargetDto> = checkboxesByTarget.filterValues { it.value }.keys.toList()

    fun updateSummary() {
        summaryBox.content = conferenceStreamStartSummary(selectedTargets().map { it.label })
        checkboxesByTarget.forEach { (target, checkbox) ->
            val detail = detailPanelsByTarget.getValue(target)
            if (checkbox.value) detail.show() else detail.hide()
        }
    }
    checkboxesByTarget.values.forEach { checkbox -> checkbox.onClick { updateSummary() } }

    fun clearAllKeys() = keyInputsByTarget.values.forEach { it.clear() }
    // Any way of closing (Escape, the close button, a click outside) empties the key fields.
    modal.addAfterDestroyHook { clearAllKeys() }

    val layoutOptions = ConferenceStreamLayout.entries.map { it.name to conferenceStreamLayoutLabel(it) }
    val layoutSelect = modal.select(options = layoutOptions, value = defaultLayout.name, label = tr("Layout"))
    val participantSelect =
        modal.searchableSelect(
            options = participantOptions,
            value = participantOptions.firstOrNull()?.first,
            label = tr("Person (nur bei \"Einzelne Person\")"),
        )
    participantSelect.hide()
    layoutSelect.subscribe {
        if (layoutSelect.value == ConferenceStreamLayout.SINGLE_PARTICIPANT.name) participantSelect.show() else participantSelect.hide()
    }

    val latencyOptions = ConferenceStreamLatencyMode.entries.map { it.name to conferenceStreamLatencyModeLabel(it) }
    val latencySelect =
        modal.select(options = latencyOptions, value = ConferenceStreamLatencyMode.STANDARD.name, label = tr("Latenz"))

    modal.div(CONFERENCE_STREAM_SECRET_BALLOT_HINWEIS) { addCssClasses("text-muted small mt-2") }

    modal.addButton(
        newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply {
            onClick {
                clearAllKeys()
                modal.hide()
            }
        },
    )
    modal.addButton(
        Button(tr("Jetzt live gehen"), style = ButtonStyle.DANGER).apply {
            onClick {
                selectionErrorBox.hide()
                val selected = selectedTargets()
                if (!conferenceStreamSelectionValid(selected.size, maxDestinations)) {
                    selectionErrorBox.content = gettext("Bitte 1 bis %1 Ziele auswählen.", maxDestinations)
                    selectionErrorBox.show()
                    return@onClick
                }
                val layout = ConferenceStreamLayout.valueOf(layoutSelect.value ?: ConferenceStreamLayout.GRID.name)
                val participantIdentity = if (layout == ConferenceStreamLayout.SINGLE_PARTICIPANT) participantSelect.value else null
                if (layout == ConferenceStreamLayout.SINGLE_PARTICIPANT && participantIdentity.isNullOrBlank()) {
                    selectionErrorBox.content = tr("Bitte eine Person für \"Einzelne Person\" auswählen.")
                    selectionErrorBox.show()
                    return@onClick
                }
                // V1.9.274: the button stays active; a missing or invalid key is a field error and the focus goes to the first such field.
                var firstProblem: BroadcastKeyInput? = null
                selected.forEach { target ->
                    val keyInput = keyInputsByTarget[target] ?: return@forEach
                    val problem = keyInput.problem()
                    if (problem != null) {
                        keyInput.showError(problem)
                        if (firstProblem == null) firstProblem = keyInput
                    } else {
                        keyInput.clearError()
                    }
                }
                firstProblem?.let {
                    it.focusInput()
                    return@onClick
                }
                val latencyMode = ConferenceStreamLatencyMode.valueOf(latencySelect.value ?: ConferenceStreamLatencyMode.STANDARD.name)
                val inputs =
                    selected.mapNotNull { target ->
                        val key = keyInputsByTarget[target]?.takeAndClear()
                        val viewerUrl =
                            (
                                viewerInputsByTarget
                                    .getValue(
                                        target,
                                    ).getElement() as? HTMLInputElement
                            )?.value?.trim()?.ifEmpty { null }
                        if (key == null && viewerUrl == null) null else ConferenceStreamBroadcastInput(target.id, key, viewerUrl)
                    }
                clearAllKeys()
                modal.hide()
                onConfirm(selected.map { it.id }, layout, latencyMode, participantIdentity, inputs)
            }
        },
    )
    modal.show()
}

/** V1.9.274 -- the hint under the optional viewer address of the start dialog and the comments panel. */
internal const val CONFERENCE_VIEWER_URL_HINT =
    "Die Adresse der Live-Sendung auf der Plattform, so wie Sie sie im Browser sehen. Damit öffnen Sie später die Kommentare."

/**
 * D6 (Norman/Raskin) -- blunt, not falsely reassuring: LiveKit has NO pause primitive (verified
 * live, see [IConferenceStreamingService] KDoc "pauseStream/resumeStream"), so this copy says
 * plainly that the platform sees an interruption and MAY end the broadcast entirely. No "Pause"
 * wording anywhere that implies a seamless resume.
 */
private fun pauseStreamConfirmDialog(
    destinationLabels: String,
    onConfirm: () -> Unit,
) {
    val modal = Modal(caption = tr("Stream unterbrechen"))
    modal.div(
        tr(
            "Die Besprechung läuft weiter. Die Zielplattform sieht eine Unterbrechung -- YouTube kann die " +
                "Übertragung dabei beenden, sodass ein neuer Link nötig wird.",
        ),
    ) { addCssClass("fw-bold") }
    modal.div(gettext("Betroffene Ziele: %1", destinationLabels)) { addCssClasses("text-muted small") }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Stream unterbrechen"), style = ButtonStyle.WARNING).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

/** D6 -- resume is a FRESH egress to the same destinations (a new `livekit_egress_id` on the same
 * row), never a seamless continuation -- this copy says so plainly, matching [pauseStreamConfirmDialog]'s
 * honesty. Lighter tier than [pauseStreamConfirmDialog]/[stopStreamConfirmDialog] (resuming is not
 * itself destructive or disclosive beyond what starting already disclosed) but still a genuine
 * confirm step, per rule 3. */
private fun resumeStreamConfirmDialog(onConfirm: () -> Unit) {
    val modal = Modal(caption = tr("Stream fortsetzen"))
    modal.div(
        tr(
            "Der Stream wird neu verbunden -- die Zielplattform sieht dies unter Umständen erneut als " +
                "neue Übertragung.",
        ),
    ) { addCssClass("fw-bold") }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Stream fortsetzen"), style = ButtonStyle.WARNING).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

/** D5 -- restates the noun ("Stream **beenden**?"), names the affected platforms by label, states
 * the meeting itself is unaffected -- matches [endRoomConfirmDialog]'s weight (danger-red body
 * text), since ending a public broadcast to external viewers is a genuinely irreversible,
 * high-stakes act, distinct from [stopRecordingConfirmDialog]'s lighter tier. */
private fun stopStreamConfirmDialog(
    destinationLabels: String,
    onConfirm: () -> Unit,
) {
    val modal = Modal(caption = tr("Live-Stream beenden"))
    modal.div(gettext("Stream beenden? Die Übertragung zu %1 endet sofort.", destinationLabels)) {
        addCssClasses("fw-bold text-danger")
    }
    modal.div(tr("Die Besprechung selbst läuft für alle Teilnehmenden unverändert weiter.")) { addCssClasses("text-muted small") }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Live-Stream beenden"), style = ButtonStyle.DANGER).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

// ================================================================================================
// Pure, DOM-independent logic -- see [ConferenceScreenTest] for coverage (no rendering harness
// exists in this module, same posture every other screen's `*ScreenTest.kt` documents).
// ================================================================================================

/** Wave 4 "Politur", D1 -- the single-button flow's auto-generated default title. German date order,
 * zero-padded, mirrors `PdfMailmergeSupport.formatGermanDate`'s non-deprecated `.day`/`.month.number`/
 * `.year` API (NOT `.dayOfMonth`/`.monthNumber`, deprecated in kotlinx-datetime 0.8.0). The digits are
 * embedded into a translated sentence (`gettext`'s msgid itself fixes the German day.month.year order
 * in every catalog -- a pre-existing, separately tracked gap, not this wave's concern), so the full
 * `formatDate`/`formatDateTime` STRING cannot be inserted as-is; only the zero-padding of the individual
 * components is shared, via `DateTime.kt`'s [pad2] (W7 -- tripwire T3 in `ClientTemporalFormatTripwireTest`
 * forbids a fourth independent `.toString().padStart(2, '0')` reimplementation), matching this file's own
 * established idiom for [conferenceRecordingStartedLabel]/[conferenceStreamStartedLabel]. Deliberately
 * includes the date, not just the time, since a room in "Aktive Besprechungen" can persist across days. */
internal fun conferenceDefaultRoomTitle(now: LocalDateTime): String {
    val day = pad2(now.day)
    val month = pad2(now.month.number)
    val hour = pad2(now.hour)
    val minute = pad2(now.minute)
    return gettext("Besprechung vom %1.%2.%3, %4:%5", day, month, now.year, hour, minute)
}

/** Mirrors `LiveKitJs.kt`'s file KDoc: `"screen_share"` is discriminated by string comparison,
 * deliberately no dedicated enum type on the JS-interop side -- this enum exists purely on the
 * screen's OWN side, to decide grid-tile vs. full-width-stage placement. */
internal enum class ConferenceTileKind { CAMERA, SCREEN_SHARE, OTHER }

internal fun conferenceTileKind(source: String): ConferenceTileKind =
    when (source) {
        "screen_share" -> ConferenceTileKind.SCREEN_SHARE
        "camera" -> ConferenceTileKind.CAMERA
        else -> ConferenceTileKind.OTHER
    }

/**
 * V1.3.x Geräteauswahl (GitHub Issue #2) -- pure, jsTest-covered device-preselection logic used by
 * `refreshDeviceOptions()`. Precedence: a PERSISTED choice (this browser's own `localStorage`, from
 * an earlier explicit dropdown pick) wins over LiveKit's own currently-active device, which in turn
 * wins over no selection at all. Either candidate is discarded if it is no longer among [available]
 * (a saved/active device that has since been unplugged) -- never pre-select a phantom device id.
 */
internal fun conferencePreferredDeviceId(
    stored: String?,
    active: String?,
    available: List<String>,
): String? {
    // V1.4.19 -- blanke Kandidaten (`""`, nur Leerraum) sind nie eine Geräte-ID (ohne Kamera-/
    // Mikrofonfreigabe liefert `enumerateDevices()` leere `deviceId`s) und werden verworfen; blanke
    // Einträge in [available] zählen nicht als Treffer.
    val usableStored = conferenceUsableDeviceId(stored)
    val usableActive = conferenceUsableDeviceId(active)
    val usableAvailable = available.filter { it.isNotBlank() }
    return when {
        usableStored != null && usableAvailable.contains(usableStored) -> usableStored
        usableActive != null && usableAvailable.contains(usableActive) -> usableActive
        else -> null
    }
}

/**
 * V1.4.19 -- `null` for a `null`/blank device id, otherwise the id unchanged. A blank id is never a
 * real device (browsers return `""` from `enumerateDevices()` until camera/microphone permission was
 * granted) and must never reach `localStorage` or LiveKit (`exact: ""` -> `OverconstrainedError`).
 */
internal fun conferenceUsableDeviceId(id: String?): String? = if (id.isNullOrBlank()) null else id

/**
 * ELB-Test-Fix 2026-09-27 (Befund 2, "Wechsel des Audio-Ausgabegeräts wirkungslos") -- the device id
 * `refreshDeviceOptions()` must actively APPLY via `switchDevice` after enumerating, or `null` when
 * nothing needs applying. Root cause of the report: the persisted `localStorage` preference was only
 * ever written INTO the dropdown (`select.value = preferred`, inside the programmatic-value guard, so
 * the `subscribe {}` handler that calls `switchDevice` never ran), never applied to LiveKit. The
 * dropdown then showed "Kopfhörer" while audio still played through the default speakers -- and
 * re-selecting the already-selected entry fires no change event, so the "switch" looked dead.
 *
 * Returns [stored] only when it is a usable id, is in [available], and differs from what LiveKit
 * reports as [active] -- a stored id equal to the active one, a stale/unplugged one, or no stored
 * preference at all yields `null` (nothing to do, the dropdown keeps showing LiveKit's own truth).
 */
internal fun conferenceStoredDeviceToApply(
    stored: String?,
    active: String?,
    available: List<String>,
): String? {
    val usableStored = conferenceUsableDeviceId(stored) ?: return null
    if (usableStored !in available.filter { it.isNotBlank() }) return null
    if (usableStored == conferenceUsableDeviceId(active)) return null
    return usableStored
}

/**
 * ELB-Test-Fix 2026-09-27 (Befund 6) -- `object-fit` for a remote camera <video> inside its fixed
 * 16:9 tile. Landscape (or still unknown, 0×0) streams fill the tile (`cover`, unchanged behaviour);
 * a portrait stream taller than it is wide is letterboxed (`contain`) so the whole frame -- and the
 * face -- stays visible, instead of a cropped horizontal band.
 */
internal fun conferenceVideoObjectFit(
    videoWidth: Int,
    videoHeight: Int,
): String = if (videoWidth > 0 && videoHeight > videoWidth) "contain" else "cover"

/** V1.4.19 -- `localStorage` read path: a stored blank/tampered value counts as "nothing stored". */
internal fun conferenceStoredDeviceId(raw: String?): String? = conferenceUsableDeviceId(raw)

/**
 * V1.4.19 -- decision `wireDeviceSelect` makes for every select-change event: `null` (do nothing) for
 * a programmatic assignment, a `null` value or a blank value (the "Wird geladen …" placeholder), else
 * the device id to switch to.
 */
internal fun conferenceDeviceSelectionToApply(
    applyingProgrammatic: Boolean,
    deviceId: String?,
): String? = if (applyingProgrammatic) null else conferenceUsableDeviceId(deviceId)

/**
 * V1.3.x Geräteauswahl -- `MediaDeviceInfo.label` is the empty string when a browser has not yet
 * granted microphone/camera permission for THIS device (spec behaviour, not a bug) -- [rawLabel]
 * blank falls back to a numbered, translated placeholder ("Mikrofon 1", "Kamera 2", ...) using
 * [index] (1-based, matching the position `refreshDeviceOptions()` enumerates the device in) instead
 * of showing an empty dropdown entry.
 */
internal fun conferenceDeviceOptionLabel(
    kind: ConferenceDeviceKind,
    rawLabel: String,
    index: Int,
): String {
    if (rawLabel.isNotBlank()) return rawLabel
    val noun =
        when (kind) {
            ConferenceDeviceKind.MICROPHONE -> gettext("Mikrofon")
            ConferenceDeviceKind.CAMERA -> gettext("Kamera")
            ConferenceDeviceKind.SPEAKER -> gettext("Lautsprecher")
        }
    return gettext("%1 %2", noun, index.toString())
}

/** V1.3.x Geräteauswahl -- the ONE place a [ConferenceDeviceKind]'s `localStorage` key is composed,
 * so [network.lapis.cloud.client.ConferenceScreen]'s read (`refreshDeviceOptions()`) and write
 * (`select.subscribe {}`'s success branch) can never drift apart. Namespaced with `lapis-cloud-`,
 * same convention as [network.lapis.cloud.client.LANGUAGE_STORAGE_KEY] in `App.kt`. */
internal fun conferenceDeviceStorageKey(kind: ConferenceDeviceKind): String = "lapis-cloud-device-${kind.jsKind}"

/** V1.3.x Geräteauswahl -- the grammatical subject (with article) [conferenceDeviceErrorMessage]/
 * [conferenceDeviceLostMessage] compose their sentences around. */
internal fun conferenceDeviceSubject(kind: ConferenceDeviceKind): String =
    when (kind) {
        ConferenceDeviceKind.MICROPHONE -> gettext("Das Mikrofon")
        ConferenceDeviceKind.CAMERA -> gettext("Die Kamera")
        ConferenceDeviceKind.SPEAKER -> gettext("Der Lautsprecher")
    }

/** V1.3.x Geräteauswahl -- shown as an error toast when a user-driven dropdown pick fails, see
 * `ConferenceScreen.kt`'s `select.subscribe {}` wiring. */
internal fun conferenceDeviceErrorMessage(
    kind: ConferenceDeviceKind,
    failure: ConferenceDeviceFailure,
): String {
    val subject = conferenceDeviceSubject(kind)
    return when (failure) {
        ConferenceDeviceFailure.PERMISSION_DENIED ->
            gettext("%1 konnte nicht gewechselt werden -- der Browser hat den Zugriff verweigert.", subject)
        ConferenceDeviceFailure.NOT_FOUND ->
            gettext("%1 konnte nicht gewechselt werden -- das Gerät wurde nicht gefunden.", subject)
        ConferenceDeviceFailure.DEVICE_IN_USE ->
            gettext("%1 konnte nicht gewechselt werden -- das Gerät wird bereits von einer anderen Anwendung verwendet.", subject)
        ConferenceDeviceFailure.OTHER -> gettext("%1 konnte nicht gewechselt werden.", subject)
    }
}

/**
 * Review fix (GitHub Issue #2 review, "dupliziertes + falsch formuliertes Fehler-Toast") -- shown as
 * an error toast when [network.lapis.cloud.client.livekit.LiveKitRoomSession.setMicrophone]/[network.lapis.cloud.client.livekit.LiveKitRoomSession.setCamera]
 * fail to ACTIVATE a device, both at the initial join (`session.setMicrophone(true)`/`.setCamera(true)`
 * right after `connect`) and on every subsequent mic/camera button click -- see those two methods'
 * own KDoc for why `RoomEvent.MediaDevicesError` (relayed here as `onMediaDevicesError`) NEVER fires
 * for a genuine dropdown device SWITCH, only for these two "enable" paths. Deliberately worded around
 * "aktiviert", never "gewechselt" like [conferenceDeviceErrorMessage] -- the previous version of this
 * toast reused that "gewechselt" wording for every mic/camera enable failure, including the initial
 * join, which never involves a switch at all.
 */
internal fun conferenceDeviceEnableErrorMessage(
    kind: ConferenceDeviceKind,
    failure: ConferenceDeviceFailure,
): String {
    val subject = conferenceDeviceSubject(kind)
    return when (failure) {
        ConferenceDeviceFailure.PERMISSION_DENIED ->
            gettext("%1 konnte nicht aktiviert werden -- der Browser hat den Zugriff verweigert.", subject)
        ConferenceDeviceFailure.NOT_FOUND ->
            gettext("%1 konnte nicht aktiviert werden -- das Gerät wurde nicht gefunden.", subject)
        ConferenceDeviceFailure.DEVICE_IN_USE ->
            gettext("%1 konnte nicht aktiviert werden -- das Gerät wird bereits von einer anderen Anwendung verwendet.", subject)
        ConferenceDeviceFailure.OTHER -> gettext("%1 konnte nicht aktiviert werden.", subject)
    }
}

/**
 * Shown as an error toast when [network.lapis.cloud.client.livekit.LiveKitRoomSession.connect]
 * fails -- the connection-path counterpart to [conferenceDeviceEnableErrorMessage], deliberately
 * built the same way (a typed failure in, a translated sentence out) so no raw LiveKit/WebRTC
 * internal string can reach a participant through `AppState.kt`'s generic `guarded {}` fallback
 * any more.
 *
 * The [ConferenceConnectFailure.RELAY_EXHAUSTED] wording names the two causes that actually
 * explain the 2026-09-10 ELB board-member report ("in some browsers audio and video do not start
 * at all") and that the participant can act on themselves, without naming any server-side
 * configuration detail -- SECURITY: this text is IDENTICAL regardless of whether this deployment
 * has `turns:` configured, so it never becomes an oracle for the organisation's relay setup.
 */
internal fun conferenceConnectErrorMessage(failure: ConferenceConnectFailure): String =
    when (failure) {
        ConferenceConnectFailure.RELAY_EXHAUSTED ->
            tr(
                "Die Audio- und Videoverbindung konnte nicht aufgebaut werden -- auch nicht über einen Relay-Server. Häufigste Ursachen: eine strenge Datenschutz-Einstellung des Browsers (z. B. Braves Schutzschilde) oder ein Netzwerk, das Videoverbindungen blockiert. Bitte lockern Sie diese Einstellung für diese Seite oder versuchen Sie es in einem anderen Netzwerk oder Browser.",
            )
        ConferenceConnectFailure.OTHER ->
            tr("Die Verbindung zur Videokonferenz konnte nicht hergestellt werden. Bitte versuchen Sie es erneut.")
    }

/** V1.3.x Geräteauswahl -- shown as an info toast when a hotplug re-enumeration (`preserveFocusedSelect
 * = true` in `refreshDeviceOptions()`) finds that the currently active device of [kind] has vanished
 * from the OS-reported device list -- LiveKit itself silently keeps using whatever the OS gives the
 * still-open track, this toast is purely informational, telling the participant a fallback device was
 * selected for the DROPDOWN's own display, not a claim that audio/video actually stopped.
 *
 * **Only called when a replacement was actually found** -- see [conferenceShouldNotifyDeviceLost]
 * (review fix, GitHub Issue #2 review, "irreführender Info-Toast bei Geräte-Verlust ohne
 * Ersatzgerät"): this function's own sentence claims "es wurde ein anderes Gerät ausgewählt", which
 * was previously shown even when [conferencePreferredDeviceId] returned `null` (no stored preference
 * AND no other device of this kind available) -- a false claim, since the dropdown then shows no
 * selection at all.
 */
internal fun conferenceDeviceLostMessage(kind: ConferenceDeviceKind): String {
    val subject = conferenceDeviceSubject(kind)
    return gettext("%1 ist nicht mehr verfügbar -- es wurde ein anderes Gerät ausgewählt.", subject)
}

/**
 * V1.3.x Geräteauswahl -- pure, jsTest-covered decision extracted from `refreshDeviceOptions()`
 * (review fix, GitHub Issue #2 review, "irreführender Info-Toast bei Geräte-Verlust ohne
 * Ersatzgerät"): whether the "device vanished" info toast ([conferenceDeviceLostMessage]) should fire
 * for this enumeration pass. The toast previously fired whenever the active device disappeared during
 * a hotplug re-enumeration, REGARDLESS of whether [conferencePreferredDeviceId] actually found a
 * replacement -- when it returns `null`, [conferenceDeviceLostMessage]'s own wording ("es wurde ein
 * anderes Gerät ausgewählt") is a false claim.
 *
 * True iff [preserveFocusedSelect] (never fires on the very first post-connect enumeration, which
 * always passes `false`), [activeBeforeRefresh] was non-null (a device WAS active before this pass),
 * that device is no longer among [availableDeviceIds] (it actually vanished, not merely re-ordered),
 * AND [preferredDeviceId] -- the SAME value `refreshDeviceOptions()` already computed via
 * [conferencePreferredDeviceId] for this call -- is non-null (a replacement was actually found).
 */
internal fun conferenceShouldNotifyDeviceLost(
    preserveFocusedSelect: Boolean,
    activeBeforeRefresh: String?,
    availableDeviceIds: List<String>,
    preferredDeviceId: String?,
): Boolean =
    preserveFocusedSelect &&
        !activeBeforeRefresh.isNullOrBlank() &&
        activeBeforeRefresh !in availableDeviceIds &&
        preferredDeviceId != null

/** Pure client-side mirror of `IConferenceService.endRoom`/`.removeParticipant`'s server-side
 * "creator OR global BOARD/ADMIN" gate (see that interface's class KDoc "Two-tier role model") --
 * a UX nicety, not the real authority (the server re-checks independently). `localMemberId == null`
 * (session not yet loaded) never grants moderator standing. */
internal fun conferenceIsModerator(
    localMemberId: String?,
    creatorMemberId: String,
    isBoardOrAdmin: Boolean,
): Boolean = localMemberId != null && (localMemberId == creatorMemberId || isBoardOrAdmin)

/** A moderator can remove anyone in the roster except the room's own creator (mirrors
 * `IConferenceService.removeParticipant`'s own server-side refusal, [IConferenceService] KDoc) and
 * except themselves (no self-removal button -- use "Verlassen" instead). */
internal fun conferenceCanRemove(
    targetMemberId: String,
    localMemberId: String?,
    creatorMemberId: String,
    canModerate: Boolean,
): Boolean =
    canModerate &&
        targetMemberId != creatorMemberId &&
        targetMemberId != localMemberId

/**
 * V1.0 Videokonferenzen, Wave 5, design review D12 -- pure, jsTest-covered tile-label composer.
 * Deliberately NO `isGuest` parameter: guest status is a dedicated pill (`ConferenceTileEntry
 * .guestBadgeEl`), never a text suffix here -- a suffix would be the first thing the tile's own
 * ellipsis-truncated name badge eats for a long display name, exactly the federated guests whose
 * name comes from a foreign server's unclamped claim.
 */
internal fun conferenceTileLabel(
    displayName: String,
    isLocal: Boolean,
    isModerator: Boolean,
): String {
    val suffix = if (isLocal) gettext(" (Sie)") else ""
    val moderatorSuffix = if (isModerator) gettext(" · Moderator") else ""
    return displayName + suffix + moderatorSuffix
}

/** Two-letter initials for the D4 camera-off avatar placeholder -- "Anna Muster" -> "AM", a single
 * name "Anna" -> "AN", blank/whitespace-only -> "?". A trailing parenthesised note such as the
 * server's " (Gast)" suffix on guest names is not part of the name and is ignored, and only
 * letters count, so "Uta Ogilvie (Gast)" -> "UO" (never "U("). */
internal fun conferenceInitials(displayName: String): String {
    val words =
        displayName
            .replace(TRAILING_NOTE, "")
            .trim()
            .split(Regex("\\s+"))
            .map { word -> word.filter { it.isLetter() } }
            .filter { it.isNotEmpty() }
    return when {
        words.isEmpty() -> "?"
        words.size == 1 -> words.first().take(2).uppercase()
        else -> (words.first().take(1) + words.last().take(1)).uppercase()
    }
}

private val TRAILING_NOTE = Regex("(\\s*\\([^)]*\\))+\\s*$")

// ------------------------------------------------------------------------------------------------
// Wave 2 "Aufzeichnung" -- pure recording helpers. `internal`, not `private`, so
// `ConferenceRecordingsPanel.kt` (same package) reuses the SAME copy/formatting rather than
// duplicating it -- design review D10 "status copy: plain German, mapped once, used everywhere".
// ------------------------------------------------------------------------------------------------

/** Design review D3 -- the one-time notice banner's exact, terminology-locked (D15) copy. A
 * top-level constant, not inlined at the one call site, so [ConferenceScreenTest] can assert
 * against the SAME literal the UI actually renders.
 *
 * gettext() (not tr()) -- read directly by ConferenceScreenTest and by recordingBanner.div(...)
 * below, not re-resolved on every widget render; see CONFERENCE_STREAM_BANNER_TEXT's own KDoc for
 * the full reasoning (same pattern, same narrow language-switch-after-first-access limitation). */
internal val CONFERENCE_RECORDING_BANNER_TEXT: String by lazy { gettext("Diese Besprechung wird ab jetzt aufgezeichnet.") }

/** V1.9.115 -- the name of the view a recording / stream shows (the setting of the room, frozen when the recording started). */
internal fun conferenceBroadcastViewLabel(view: ConferenceBroadcastView): String =
    when (view) {
        ConferenceBroadcastView.RASTER -> gettext("Raster")
        ConferenceBroadcastView.SPEAKER -> gettext("Sprecher groß")
    }

/** V1.9.115 -- the notice banner: the fixed sentence of D3, extended by the view the recording shows once it is known. */
internal fun conferenceRecordingBannerText(layout: ConferenceRecordingLayout?): String =
    if (layout == null) {
        CONFERENCE_RECORDING_BANNER_TEXT
    } else {
        CONFERENCE_RECORDING_BANNER_TEXT + " " + gettext("Ansicht: %1.", conferenceRecordingLayoutLabel(layout))
    }

/**
 * V1.9.294 -- the name of the layout a recording shows (chosen when it started). The words of the former view labels are kept
 * ("Raster", "Sprecher groß") so the notice for everybody in the room reads as before; the dialog select uses the same labels.
 */
internal fun conferenceRecordingLayoutLabel(layout: ConferenceRecordingLayout): String =
    when (layout) {
        ConferenceRecordingLayout.GRID -> conferenceBroadcastViewLabel(ConferenceBroadcastView.RASTER)
        ConferenceRecordingLayout.SPEAKER -> conferenceBroadcastViewLabel(ConferenceBroadcastView.SPEAKER)
        ConferenceRecordingLayout.SINGLE_PARTICIPANT -> gettext("Einzelne Person")
    }

/** V1.9.115 -- the layout the start dialog of a stream pre-selects for the room's view setting. */
internal fun conferenceStreamLayoutOf(view: ConferenceBroadcastView): ConferenceStreamLayout =
    when (view) {
        ConferenceBroadcastView.RASTER -> ConferenceStreamLayout.GRID
        ConferenceBroadcastView.SPEAKER -> ConferenceStreamLayout.SPEAKER
    }

/** Review-round-1 fix (2026-08-09) -- poll interval for `enterCall`'s local
 * `pollInFlightRecordingStatus` loop. See that function's own KDoc for why this exists and why 15s
 * (the README's own suggested lower bound, close to the server-side poller's 10s default tick). */
internal const val CONFERENCE_RECORDING_POLL_INTERVAL_MS = 15_000L

/** Review-round-1 fix (2026-08-09) -- whether [enterCall]'s local `pollInFlightRecordingStatus`
 * loop still needs to keep polling for the currently-tracked recording. `STOPPING` is included,
 * not only `PROCESSING`: the LiveKit-push-triggered [refreshRecordingState] can itself observe a
 * still-`STOPPING` row if the server-side poller has not yet ticked, and that row still needs to
 * be watched until it moves on. `null`/`RECORDING`/`READY`/`FAILED` all mean "nothing to poll for"
 * -- `null` because there is no tracked recording, `RECORDING` because the control is already
 * correctly enabled and LiveKit's own push covers it, `READY`/`FAILED` because those are terminal. */
internal fun conferenceRecordingNeedsPoll(status: ConferenceRecordingStatus?): Boolean =
    status == ConferenceRecordingStatus.STOPPING || status == ConferenceRecordingStatus.PROCESSING

/** Review-round-1 fix (2026-08-09) -- pure lookup used by [enterCall]'s local
 * `pollInFlightRecordingStatus`: finds the recording matching [stalledId] inside a
 * `listRecordings()` batch. Needed because
 * `IConferenceRecordingService.getActiveRecording` only ever returns `RECORDING`/`STOPPING` rows
 * (`ACTIVE_RECORDING_STATUSES` server-side) -- once the poller advances a row to `PROCESSING`/
 * `READY`/`FAILED`, `getActiveRecording` silently stops returning it, and `listRecordings` (which
 * has no status filter) is the only way left to find out what actually happened to it. */
internal fun conferenceFindRecordingById(
    recordings: List<ConferenceRecordingDto>,
    stalledId: String,
): ConferenceRecordingDto? = recordings.firstOrNull { it.id == stalledId }

/** Design review D10's status-copy table -- the ONE place this mapping exists. Never "processing"/
 * other technical jargon (D10's own explicit example). */
internal fun conferenceRecordingStatusLabel(status: ConferenceRecordingStatus): String =
    when (status) {
        ConferenceRecordingStatus.RECORDING -> gettext("Wird aufgezeichnet")
        ConferenceRecordingStatus.STOPPING -> gettext("Wird beendet …")
        ConferenceRecordingStatus.PROCESSING -> gettext("Wird zusammengeführt …")
        ConferenceRecordingStatus.READY -> gettext("Bereit")
        ConferenceRecordingStatus.FAILED -> gettext("Fehlgeschlagen")
    }

/** Bootstrap hue per [ConferenceRecordingStatus], for [statusBadge] in `ConferenceRecordingsPanel.kt`
 * (see that file's own D10/D12 reasoning for why FAILED reuses "danger" but is ALSO sorted to the
 * top by [conferenceRecordingListSorted] -- color alone is never the only signal here). */
internal fun conferenceRecordingStatusColor(status: ConferenceRecordingStatus): String =
    when (status) {
        ConferenceRecordingStatus.RECORDING -> "danger"
        ConferenceRecordingStatus.STOPPING -> "warning"
        ConferenceRecordingStatus.PROCESSING -> "info"
        ConferenceRecordingStatus.READY -> "success"
        ConferenceRecordingStatus.FAILED -> "danger"
    }

/** D7's Zugriffsebene select / the Lobby list's own access-level display -- German labels for
 * [DocumentAccessLevel], deliberately spelling out the CONSEQUENCE-bearing name ("Vorstand", not the
 * enum literal `BOARD_ONLY`) since D7 requires the choice to be legible at the moment it is made. */
internal fun conferenceRecordingAccessLevelLabel(level: DocumentAccessLevel): String =
    when (level) {
        DocumentAccessLevel.PUBLIC_MEMBERS -> gettext("Mitglieder")
        DocumentAccessLevel.BOARD_ONLY -> gettext("Vorstand")
        DocumentAccessLevel.ADMIN_ONLY -> gettext("Administration")
    }

/**
 * Gates the moderator's "Aufzeichnung starten" control -- mirrors the server's OWN gate
 * (`ConferenceRecordingService.startRecording`: creator-or-BOARD/ADMIN, recording configured, no
 * already-active recording for this room) as a UX nicety, exactly like [conferenceIsModerator]/
 * [conferenceCanRemove] already do for Wave 1's own moderator actions -- the server re-checks
 * independently regardless. [activeRecording] non-`null` (RECORDING or STOPPING, the only statuses
 * [IConferenceRecordingService.getActiveRecording] ever returns) blocks a second recording -- this
 * wave forbids multiple simultaneous recordings per room.
 */
internal fun recordingCanStart(
    canModerate: Boolean,
    recordingAvailable: Boolean,
    activeRecording: ConferenceRecordingDto?,
    captureBlocked: Boolean = false,
): Boolean = canModerate && recordingAvailable && activeRecording == null && !captureBlocked

/** V1.9.158 -- the reason line of an event room whose recording / streaming is blocked (moderators only); `null` when nothing blocks. */
internal fun conferenceEventCaptureBlockedReason(state: ConferenceEventCaptureState): String? =
    when (state) {
        ConferenceEventCaptureState.EVENT_ROOM_CAPTURE_BLOCKED_BY_ADMIN ->
            tr(
                "Aufzeichnung und Live-Stream sind für Veranstaltungen auf diesem Server nicht aktiviert. Bitte wenden Sie sich an die Administration.",
            )
        ConferenceEventCaptureState.EVENT_ROOM_CAPTURE_BLOCKED_BY_ORGANIZER ->
            tr("Die Organisatoren haben Aufzeichnung und Live-Stream für diese Veranstaltung nicht freigegeben.")
        else -> null
    }

/** V1.9.158 -- the access levels the start dialog offers: an event recording is for the board or the administration only. */
internal fun conferenceRecordingAccessOptions(eventCapture: ConferenceEventCaptureState): List<DocumentAccessLevel> =
    if (eventCapture == ConferenceEventCaptureState.NONE) {
        DocumentAccessLevel.entries
    } else {
        listOf(DocumentAccessLevel.BOARD_ONLY, DocumentAccessLevel.ADMIN_ONLY)
    }

/** V1.9.158 -- guest access, invitation, session binding and renaming do not exist for an event room (the event page owns them). */
internal fun conferenceSetupRowsVisible(eventCapture: ConferenceEventCaptureState): Boolean =
    eventCapture == ConferenceEventCaptureState.NONE

/** The in-call detail line's "Aufzeichnung gestartet von X um HH:MM" copy -- zero-padded 24h time via
 * `DateTime.kt`'s [pad2] (W7, shared with [conferenceDefaultRoomTitle]/[conferenceStreamStartedLabel]),
 * matching this codebase's plain-German, non-technical copy posture throughout this screen. */
internal fun conferenceRecordingStartedLabel(
    startedByDisplayName: String,
    startedAt: LocalDateTime,
): String {
    val hour = pad2(startedAt.hour)
    val minute = pad2(startedAt.minute)
    return gettext("Aufzeichnung gestartet von %1 um %2:%3", startedByDisplayName, hour, minute)
}

/** `mm:ss` under an hour, `h:mm:ss` at/above -- `null` (composition not finished yet, or the value
 * is simply unknown) renders as an em dash, never a blank string or "0:00" (which would misleadingly
 * imply a known, zero-length recording). */
internal fun conferenceRecordingDurationLabel(seconds: Long?): String {
    if (seconds == null) return "–"
    val totalSeconds = seconds.coerceAtLeast(0)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    return if (hours > 0) {
        "$hours:${minutes.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
    } else {
        "$minutes:${secs.toString().padStart(2, '0')}"
    }
}

/** `document.title` prefix while `isRecording` -- a plain "● " marker (not an emoji, to avoid
 * platform-inconsistent tab-title rendering) so a BACKGROUNDED tab still signals recording, per the
 * design review's own "optionally prefix document.title" note. */
internal fun conferenceRecordingDocumentTitle(
    baseTitle: String,
    isRecording: Boolean,
): String = if (isRecording) "● $baseTitle" else baseTitle

/**
 * Design review D12: a FAILED recording must not wait to be discovered by someone browsing a long
 * list -- sorted to the front, ahead of everything else, WITHOUT disturbing the server's own
 * newest-first ordering within either partition (Kotlin's `sortedByDescending` is a STABLE sort, so
 * "FAILED first" is the only change this makes; relative order inside "FAILED" and inside
 * "everything else" is preserved exactly as the server returned it).
 *
 * **Since `listRecordings` became paginated, this re-sorts the CURRENT PAGE only** -- it can no
 * longer pull a FAILED recording from page 3 onto page 1, because the caller never has page 3's rows
 * in hand. That is a deliberate, accepted narrowing rather than an oversight: the alternative (a
 * server-side FAILED-first `ORDER BY`) would make the pager's own ordering depend on a status that
 * changes underneath it while a moderator pages through, which is the worse failure mode. Within a
 * page, D12's promise is unchanged.
 */
internal fun conferenceRecordingListSorted(recordings: List<ConferenceRecordingDto>): List<ConferenceRecordingDto> =
    recordings.sortedByDescending { it.status == ConferenceRecordingStatus.FAILED }

/**
 * Gates the "Löschen" control on a recording row in the Lobby's "Aufzeichnungen" section -- a client-
 * side mirror of `ConferenceRecordingService.deleteRecording`'s own server gate (moderator-or-
 * privileged AND a terminal status), exactly like [recordingCanStart]/[conferenceIsModerator]
 * already mirror their own server rules. The server re-checks independently; this only decides
 * whether to OFFER the action.
 *
 * The mirror is deliberately CONSERVATIVE on the first half. The server's real predicate is "the
 * ROOM's creator, or BOARD/ADMIN", but [ConferenceRecordingDto] carries no room-creator field and
 * the room itself is usually long ended (a recording outlives its room, D9) -- so there is nothing
 * locally to compare against. [isBoardOrAdmin] is checked as-is; for everyone else the stand-in is
 * "I started this recording myself", which IMPLIES moderator standing at the time it was started
 * (`startRecording` is itself creator-or-privileged-only, so a non-privileged starter can only have
 * been the room's creator). The one direction this can be wrong is under-offering -- a room creator
 * who did not start the recording and is not privileged sees no button even though the server would
 * accept them -- which is the harmless direction: a refused click is a worse experience than a
 * missing one. `localMemberId == null` (session not yet loaded) never grants anything.
 */
internal fun conferenceRecordingCanDelete(
    recording: ConferenceRecordingDto,
    localMemberId: String?,
    isBoardOrAdmin: Boolean,
): Boolean {
    val terminal =
        recording.status == ConferenceRecordingStatus.READY || recording.status == ConferenceRecordingStatus.FAILED
    val mayModerate = isBoardOrAdmin || (localMemberId != null && localMemberId == recording.startedByMemberId)
    return terminal && mayModerate
}

/** Rough, human-scale file-size label for the Lobby's download link (D9: "given file sizes running
 * into hundreds of MB on metered/mobile connections") -- deliberately coarse (whole megabytes, no
 * decimal), this is a heads-up before a large download, not a precise byte count. */
internal fun conferenceRecordingFileSizeLabel(bytes: Long): String {
    val megabytes = (bytes / 1_000_000L).coerceAtLeast(if (bytes > 0) 1L else 0L)
    return "≈ $megabytes MB"
}

// ------------------------------------------------------------------------------------------------
// Wave 3 "Externes Streaming" -- pure streaming helpers. `internal`, not `private`, so
// [ConferenceStreamingUiTest] (this package) covers them directly without a rendering harness, same
// posture Wave 2's own pure helpers above already establish.
// ------------------------------------------------------------------------------------------------

/** Design review D3 -- one row per active subsystem, never merged. See [conferenceStatusBadgeRows]. */
internal data class ConferenceStatusBadgeRow(
    val text: String,
    val color: String,
)

/**
 * Live-verification fix (2026-08-09, Wave 3 verification step) -- the verb phrase [conferenceStatusBadgeRows]
 * uses for its streaming row, branched on [ConferenceStreamStatus] instead of the single hardcoded
 * "läuft" the badge originally always rendered. Found live: pausing a stream correctly flips
 * `activeStreamDto.status` to `PAUSED` (the moderator control row and [updateStreamTargetsPanel]
 * both react to that correctly), but the top badge kept reading "◆ Live-Stream läuft → ..." the
 * entire time the stream was paused -- a real, reproducible false statement in exactly the
 * transparency surface D8/finding-7 exists to keep honest, discovered by actually pausing a real
 * stream against the live Colima stack, not merely by reading the code. [conferenceStreamStatusLabel]
 * (D7/D10's own German status-copy table) already had the right words for every non-LIVE status but
 * was, until this fix, dead code from the badge's own perspective -- only ever exercised by its own
 * unit test, never wired into [conferenceStatusBadgeRows]. This function is the wiring fix, kept
 * separate from [conferenceStreamStatusLabel] (rather than reusing its bare "Live"/"Unterbrochen"
 * nouns directly) because the badge needs a full verb phrase ("läuft"/"ist unterbrochen") to read as
 * a sentence together with the "→ labels" suffix, not a status noun.
 *
 * **[pauseReason] -- V1.0 Wave 9 "Stream-Pause bei geheimen Abstimmungen":** `PAUSED` alone is no
 * longer honest enough. `SECRET_BALLOT` gets its OWN phrase ("ist wegen geheimer Abstimmung
 * unterbrochen") so a participant sees at a glance that this is the automatic, temporary,
 * server-enforced protection -- not a moderator's manual click (which keeps the pre-Wave-9 plain
 * "ist unterbrochen"). Every call site must now pass the DTO's own `pauseReason` alongside its
 * `status`; there is no default, same "no silent fallback" posture the rest of this wave takes for
 * `SecretBallotStreamGuard` server-side (D6 in the Wave 9 implementation plan).
 */
internal fun conferenceStreamBadgeVerbPhrase(
    status: ConferenceStreamStatus,
    pauseReason: ConferenceStreamPauseReason?,
): String =
    when (status) {
        ConferenceStreamStatus.STARTING -> gettext("wird gestartet")
        ConferenceStreamStatus.LIVE -> gettext("läuft")
        ConferenceStreamStatus.PAUSED ->
            when (pauseReason) {
                ConferenceStreamPauseReason.SECRET_BALLOT -> gettext("ist wegen geheimer Abstimmung unterbrochen")
                // V1.9.254: the room pause
                ConferenceStreamPauseReason.ROOM_PAUSE -> gettext("ist wegen der Pause angehalten")
                ConferenceStreamPauseReason.MANUAL, null -> gettext("ist unterbrochen")
            }
        ConferenceStreamStatus.PAUSING -> gettext("wird angehalten")
        ConferenceStreamStatus.STOPPING -> gettext("wird beendet")
        ConferenceStreamStatus.ENDED, ConferenceStreamStatus.FAILED -> gettext("ist beendet")
    }

/**
 * The Wave 2 badge fix (finding 7, design review D8, launch-blocking) -- renders from SERVER state
 * ([activeRecording]/[activeStream]), never from the raw LiveKit `Room.isRecording` push boolean,
 * which LiveKit sets `true` for ANY active egress including a streaming-only one. Recording and
 * streaming get DISTINCT rows with distinct leading glyphs ("●" vs "◆", not relying on red-vs-red
 * alone, Kare's colorblind-legibility note) -- both render simultaneously, stacked, never merged
 * into one aggregate line, so "which platforms are live" stays legible even with both active.
 * [activeStream]'s destination LABELS only, never url/key (matches [ConferenceStreamTargetStatusDto]'s
 * own narrower shape).
 *
 * **The streaming row's verb phrase and color both track [ConferenceStreamDto.status]** (see
 * [conferenceStreamBadgeVerbPhrase] KDoc for the live-discovered bug this closes) -- `PAUSED` reads
 * "ist unterbrochen" in `secondary` (calm, not alarm-red), matching [conferenceStreamStatusColor]'s
 * own PAUSED color exactly, rather than the alarm-red "läuft" a paused stream is NOT currently doing.
 */
internal fun conferenceStatusBadgeRows(
    activeRecording: ConferenceRecordingDto?,
    activeStream: ConferenceStreamDto?,
): List<ConferenceStatusBadgeRow> {
    val rows = mutableListOf<ConferenceStatusBadgeRow>()
    if (activeRecording != null) {
        rows += ConferenceStatusBadgeRow(gettext("● Aufzeichnung läuft"), "danger")
    }
    if (activeStream != null) {
        val labels = activeStream.targets.joinToString(", ") { it.label }.ifBlank { gettext("unbekanntes Ziel") }
        val verbPhrase = conferenceStreamBadgeVerbPhrase(activeStream.status, activeStream.pauseReason)
        rows +=
            ConferenceStatusBadgeRow(
                gettext("◆ Live-Stream %1 → %2", verbPhrase, labels),
                conferenceStreamStatusColor(activeStream.status),
            )
    }
    return rows
}

/** `document.title` prefix while EITHER subsystem is active -- extends [conferenceRecordingDocumentTitle]'s
 * own "● " marker (not an emoji, same cross-platform-tab-rendering reasoning) to cover streaming too,
 * per the Wave 3 badge fix. [conferenceRecordingDocumentTitle] itself is left untouched (still used
 * by its own pre-existing unit test) -- this is the function [enterCall] actually calls now. */
internal fun conferenceMediaDocumentTitle(
    baseTitle: String,
    isRecording: Boolean,
    isStreaming: Boolean,
): String = if (isRecording || isStreaming) "● $baseTitle" else baseTitle

/** Design review D10's status-copy table, streaming's own version -- the ONE place this mapping
 * exists. `STARTING` reads "Verbindung wird hergestellt…", matching [conferenceStreamTargetStatusLabel]'s
 * `PENDING` copy, since both describe the same live-verified ~12s async LiveKit-connect window. */
internal fun conferenceStreamStatusLabel(status: ConferenceStreamStatus): String =
    when (status) {
        ConferenceStreamStatus.STARTING -> gettext("Verbindung wird hergestellt …")
        ConferenceStreamStatus.LIVE -> gettext("Live")
        ConferenceStreamStatus.PAUSING -> gettext("Wird angehalten …")
        ConferenceStreamStatus.PAUSED -> gettext("Unterbrochen")
        ConferenceStreamStatus.STOPPING -> gettext("Wird beendet …")
        ConferenceStreamStatus.ENDED -> gettext("Beendet")
        ConferenceStreamStatus.FAILED -> gettext("Fehlgeschlagen")
    }

internal fun conferenceStreamStatusColor(status: ConferenceStreamStatus): String =
    when (status) {
        ConferenceStreamStatus.STARTING -> "warning"
        ConferenceStreamStatus.LIVE -> "danger"
        ConferenceStreamStatus.PAUSING -> "warning"
        ConferenceStreamStatus.PAUSED -> "secondary"
        ConferenceStreamStatus.STOPPING -> "warning"
        ConferenceStreamStatus.ENDED -> "secondary"
        ConferenceStreamStatus.FAILED -> "danger"
    }

/**
 * Design review D7 -- three DISTINCT states, never collapsed into a binary "streaming: yes/no":
 * `PENDING` ("Verbindung wird hergestellt…", the honest interim state Atkinson/Kay insisted on --
 * see [updateStreamTargetsPanel]), `ACTIVE` ("Live"), `FINISHED`/`FAILED` (ended/failed, with the
 * sanitized [ConferenceStreamTargetStatusDto.failureReason] shown alongside when present).
 */
internal fun conferenceStreamTargetStatusLabel(status: ConferenceStreamTargetStatus): String =
    when (status) {
        ConferenceStreamTargetStatus.PENDING -> gettext("Verbindung wird hergestellt …")
        ConferenceStreamTargetStatus.ACTIVE -> gettext("Live")
        ConferenceStreamTargetStatus.FINISHED -> gettext("Beendet")
        ConferenceStreamTargetStatus.FAILED -> gettext("Fehlgeschlagen")
    }

internal fun conferenceStreamTargetStatusColor(status: ConferenceStreamTargetStatus): String =
    when (status) {
        ConferenceStreamTargetStatus.PENDING -> "warning"
        ConferenceStreamTargetStatus.ACTIVE -> "success"
        ConferenceStreamTargetStatus.FINISHED -> "secondary"
        ConferenceStreamTargetStatus.FAILED -> "danger"
    }

/** [startStreamDialog]'s Layout-Auswahl -- German labels, terminology matching
 * [network.lapis.cloud.shared.domain.ConferenceStreamLayout]'s own KDoc ("Galerie"/"Sprecher" render
 * through LiveKit's Room-Composite web template; "Einzelne Person" is the Chrome-free, template-free
 * `StartParticipantEgress` path). */
internal fun conferenceStreamLayoutLabel(layout: ConferenceStreamLayout): String =
    when (layout) {
        ConferenceStreamLayout.GRID -> gettext("Galerie")
        ConferenceStreamLayout.SPEAKER -> gettext("Sprecher")
        ConferenceStreamLayout.SINGLE_PARTICIPANT -> gettext("Einzelne Person")
    }

/** [startStreamDialog]'s Latenz-Auswahl -- BOTH branches verified live against the real container
 * (see [network.lapis.cloud.shared.domain.ConferenceStreamLatencyMode] KDoc "GO decision"), so
 * unlike a not-yet-verified control this one ships without a go/no-go caveat (design review D10). */
internal fun conferenceStreamLatencyModeLabel(mode: ConferenceStreamLatencyMode): String =
    when (mode) {
        ConferenceStreamLatencyMode.STANDARD -> gettext("Standard")
        ConferenceStreamLatencyMode.LOW_LATENCY -> gettext("Niedrige Latenz")
    }

/**
 * Gates the moderator's "Live-Stream starten …" control -- mirrors the server's OWN gate
 * (`ConferenceStreamingService.startStream`: creator-or-BOARD/ADMIN, streaming configured, no
 * already-active stream for this room) as a UX nicety, exactly like [recordingCanStart] already
 * does for Wave 2's own moderator action -- the server re-checks independently regardless.
 */
internal fun conferenceStreamCanStart(
    canModerate: Boolean,
    streamingAvailable: Boolean,
    activeStream: ConferenceStreamDto?,
    captureBlocked: Boolean = false,
): Boolean = canModerate && streamingAvailable && activeStream == null && !captureBlocked

/** [startStreamDialog]'s destination-checklist bound -- `IConferenceStreamingService.startStream`
 * throws `ConflictException` on an empty or over-cap `destinationIds`; this is the client-side UX
 * pre-check mirroring that bound, never the security boundary itself. */
internal fun conferenceStreamSelectionValid(
    selectedCount: Int,
    maxDestinations: Int,
): Boolean = selectedCount in 1..maxDestinations

/**
 * Design review D2 -- the destination checklist's OWN live summary line, updated on every checkbox
 * toggle: names the SELECTED destinations by LABEL and restates irrevocability in plain German, so
 * the confirm surface stays legible (Norman: "the friction that matters is making sure you know
 * exactly who's about to see this", not proving intent via a retype step, see [startStreamDialog]).
 */
internal fun conferenceStreamStartSummary(selectedLabels: List<String>): String =
    if (selectedLabels.isEmpty()) {
        gettext("Bitte wählen Sie mindestens ein Ziel aus.")
    } else {
        gettext(
            "Sie starten jetzt einen Live-Stream zu: %1. Diese Ziele sind sofort öffentlich sichtbar -- die " +
                "Übertragung kann NICHT zurückgeholt werden, sobald Teilnehmende gesprochen haben.",
            selectedLabels.joinToString(", "),
        )
    }

/** [startStreamDialog]'s mandatory, static Hinweis -- V1.0 Wave 9 "Stream-Pause bei geheimen
 * Abstimmungen" REPLACES the pre-Wave-9 "no automatic protection exists" copy: the server now DOES
 * pause and resume the stream automatically for a `secret`/geheim election or systemic-consensus
 * rating bound to this room via [IConferenceService.setRoomMeeting] -- see
 * `network.lapis.cloud.server.rpc.SecretBallotStreamLock`/`SecretBallotStreamGuard` KDoc. The last
 * sentence (room must be bound to a Sitzung) is load-bearing, not decorative: without
 * [meetingBindingRow]'s binding this protection is completely inert, and a moderator who has not read
 * that far would otherwise wrongly assume every stream is automatically protected.
 *
 * **Security-audit MAJOR-3 wording fix**: the pre-fix copy claimed "Diese Sperre lässt sich nicht
 * abschalten" (this lock cannot be turned off) -- overstated. `setRoomMeeting`'s Lösen-Pfad (see that
 * method's own KDoc) DOES let a global BOARD/ADMIN change the room's Sitzung-Bindung outside a
 * running or imminent secret ballot, which -- for a FUTURE ballot on that Sitzung -- removes the
 * protection pre-emptively. What is actually true, and what this copy now says instead: for the
 * DURATION of a running or imminent secret ballot the binding cannot be changed by anyone, so the
 * protection cannot be switched off out from under an ballot that is already open or about to open.
 *
 * gettext() (not tr()), and evaluated once via `by lazy` rather than per-render -- both KDoc'd
 * on CONFERENCE_STREAM_BANNER_TEXT below apply here identically. */
internal val CONFERENCE_STREAM_SECRET_BALLOT_HINWEIS: String by lazy {
    gettext(
        "Sobald aus dieser Sitzung heraus eine geheime Abstimmung geöffnet wird, unterbricht der " +
            "Server den Stream automatisch und setzt ihn nach dem Ende der Stimmabgabe von selbst " +
            "fort. Während eine geheime Abstimmung läuft oder unmittelbar bevorsteht, kann niemand -- " +
            "auch nicht der Raum-Ersteller -- diese Zuordnung ändern oder lösen; nur Vorstand/Admin " +
            "können sie außerhalb dieser Zeitfenster überhaupt anpassen. Die Zielplattform sieht dabei " +
            "eine echte Unterbrechung -- YouTube kann die Übertragung beenden, sodass ein neuer Link " +
            "nötig wird. Voraussetzung: dieser Raum ist einer Sitzung zugeordnet.",
    )
}

/** [streamBanner]'s exact, terminology-locked copy -- mirrors [CONFERENCE_RECORDING_BANNER_TEXT]'s
 * own precedent (a top-level constant so [ConferenceStreamingUiTest] can assert against the SAME
 * literal the UI actually renders).
 *
 * gettext() (not tr()) -- this `val` is read directly (e.g. by ConferenceStreamingUiTest and by
 * streamBanner.div(...) below), not passed live through a widget's render pass every time, so
 * tr()'s deferred-marker resolution never fires; gettext() resolves once, immediately, at the
 * `by lazy` block's first access (deferred past module-load specifically so I18n.manager is
 * already initialized by then -- see this property's own site history/KDoc precedent on
 * CONFERENCE_RECORDING_BANNER_TEXT). Note this means a language switch AFTER first access won't
 * retranslate this one specific banner without a page reload -- an accepted, narrow limitation of
 * the `by lazy` pattern itself, not something this i18n wave introduces new. */
internal val CONFERENCE_STREAM_BANNER_TEXT: String by lazy { gettext("Diese Besprechung wird ab jetzt live gestreamt.") }

/** [pollInFlightStreamStatus]'s poll interval -- same reasoning as [CONFERENCE_RECORDING_POLL_INTERVAL_MS]
 * (the README's own suggested 15-30s cadence, close to but not faster than `StreamPoller`'s own
 * server-side 10s default tick, `ConferenceStreamingConfig.DEFAULT_POLL_INTERVAL_SECONDS`). */
internal const val CONFERENCE_STREAM_POLL_INTERVAL_MS = 15_000L

/**
 * [pollInFlightStreamStatus]'s "still needs polling?" predicate -- takes the WHOLE DTO, not just
 * [ConferenceStreamDto.status], because the honest interim signal design review D7 requires
 * (per-target `PENDING`, the live-verified ~12s async LiveKit-connect window) can still be true
 * while the top-level status has ALREADY settled to steady-state `LIVE` -- see
 * [network.lapis.cloud.shared.rpc.IConferenceStreamingService.startStream] KDoc for why the
 * top-level `STARTING` state itself is usually too brief to observe (this codebase's `startStream`/
 * `resumeStream` call LiveKit synchronously and return the settled `LIVE`/`FAILED` result in one
 * round trip; `STARTING`/`STOPPING` mainly matter for crash-recovery reconciliation).
 *
 * **V1.0 Wave 9 "Stream-Pause bei geheimen Abstimmungen":** `PAUSING` (the fail-closed "StopEgress
 * requested, not yet confirmed" transitional state, see `ConferenceStreamStatus.PAUSING` KDoc) needs
 * polling for the same crash-recovery reason `STARTING`/`STOPPING` already do. `PAUSED` with
 * [ConferenceStreamPauseReason.SECRET_BALLOT] ALSO needs polling -- critically, this is the ONE
 * `PAUSED` case that does, since the server transitions it back to `LIVE` entirely on its own once
 * the secret ballot closes (`SecretBallotStreamGuard.resumeStreamsForMeeting`), with no LiveKit push
 * reaching this client. A manually paused stream (`MANUAL`/`null` reason) still correctly does NOT
 * need polling -- only a moderator's own click can resume it, and that click already updates
 * [activeStreamDto] directly (see [onStreamResumeClicked]).
 */
internal fun conferenceStreamNeedsPoll(
    stream: ConferenceStreamDto?,
    canManage: Boolean = false,
): Boolean {
    if (stream == null) return false
    // V1.9.275: a moderator sees a target fail (and the automatic retry run) while the stream is LIVE -- the room pushes nothing for that.
    if (canManage && stream.status == ConferenceStreamStatus.LIVE) return true
    if (stream.status == ConferenceStreamStatus.STARTING || stream.status == ConferenceStreamStatus.STOPPING) return true
    if (stream.status == ConferenceStreamStatus.PAUSING) return true
    if (stream.status == ConferenceStreamStatus.PAUSED && stream.pauseReason == ConferenceStreamPauseReason.SECRET_BALLOT) return true
    // V1.9.254: the server restarts a room-pause stream by itself once the room is resumed -- no LiveKit push reaches this client for that
    if (stream.status == ConferenceStreamStatus.PAUSED && stream.pauseReason == ConferenceStreamPauseReason.ROOM_PAUSE) return true
    return stream.targets.any { it.status == ConferenceStreamTargetStatus.PENDING }
}

/** [pollInFlightStreamStatus]'s terminal-state fallback lookup -- mirrors [conferenceFindRecordingById]'s
 * own precedent exactly, applied to `listStreams` instead of `listRecordings`. */
internal fun conferenceFindStreamById(
    streams: List<ConferenceStreamDto>,
    streamId: String,
): ConferenceStreamDto? = streams.firstOrNull { it.id == streamId }

/** The in-call detail line's "Live-Stream gestartet von X um HH:MM · Layout" copy -- mirrors
 * [conferenceRecordingStartedLabel]'s own zero-padded 24h time format, with the chosen
 * [ConferenceStreamLayout] appended since (unlike recording) it is a moderator-chosen setting worth
 * surfacing to every participant reading this line. */
internal fun conferenceStreamStartedLabel(
    startedByDisplayName: String,
    startedAt: LocalDateTime,
    layout: ConferenceStreamLayout,
): String {
    val hour = pad2(startedAt.hour)
    val minute = pad2(startedAt.minute)
    return gettext(
        "Live-Stream gestartet von %1 um %2:%3 · %4",
        startedByDisplayName,
        hour,
        minute,
        conferenceStreamLayoutLabel(layout),
    )
}

// ================================================================================================
// Wave 4 "Politur" -- D1/D3/D10 pure helpers. Same DOM-free unit-test posture as the rest of this
// file's pure-logic sections -- [enterCall]'s own raw-DOM wiring (`applyConferenceGridReflow`,
// `renderConnectionState`, the inline rename row) is out of scope here, covered only structurally by
// this wave's live-browser verification, not a unit test.
// ================================================================================================

/** D1 -- client-side mirror of `ConferenceService.renameRoom`'s own `MAX_TITLE_LENGTH` (200) --
 * duplicated here only as a client-side UX pre-check (same "not the real boundary" posture
 * [conferenceStreamSelectionValid] already documents for its own server-side mirror), the server
 * re-validates independently regardless. */
internal const val MAX_ROOM_TITLE_LENGTH_CLIENT = 200

/** V1.0 Videokonferenzen, Wave 6 -- client-side mirror of `ConferenceBreakoutService`'s own
 * `MAX_BREAKOUT_ROOMS` (20) -- same "not the real boundary" posture as [MAX_ROOM_TITLE_LENGTH_CLIENT]. */
internal const val MAX_BREAKOUT_ROOMS_CLIENT = 20

/** V1.9.115 -- the beat of the speaker views (ms): while somebody speaks and the view follows the speaker, the smoothing is fed and the layout re-evaluated this often. */
internal const val CONFERENCE_VIEW_BEAT_MS = 250L

/** V1.9.115 -- width of one arrow of the strip / pager (a 44 px touch target), used to compute how many thumbnails fit. */
internal const val CONFERENCE_PAGER_BUTTON_PX = 44.0

/** D3 -- [enterCall]'s periodic `sweepGridReflow` cadence; the SOLE trigger for
 * `applyConferenceGridReflow` (see that function's own KDoc "Required change 1"). Approved as
 * specified -- matches the debounce cadence real conferencing UIs (Zoom/Meet) use for speaker-view
 * switching. */
internal const val CONFERENCE_GRID_REFLOW_SWEEP_INTERVAL_MS = 2_000L

/** V1.4.19 -- [enterCall]'s `sweepVideoWatchdog` cadence: how often `<video>` elements under the call
 * panel that the browser paused (e.g. after being detached for longer than one task by a KVision
 * re-render) are resumed. Short enough that a freeze is barely visible, cheap enough (one
 * `querySelectorAll` over the call panel) to run for the whole call. */
internal const val CONFERENCE_VIDEO_WATCHDOG_INTERVAL_MS = 500L

/**
 * V1.4.19 -- pure decision for the video-resume watchdog: a `<video>` needs an explicit `play()`
 * only when it is in the document, paused, not ended, and still has a live [MediaStream] attached.
 * `ended`/inactive streams are never resumed (would loop on a dead track).
 */
internal fun conferenceVideoNeedsResume(
    isConnected: Boolean,
    paused: Boolean,
    ended: Boolean,
    hasSrcObject: Boolean,
    streamActive: Boolean,
): Boolean = isConnected && paused && !ended && hasSrcObject && streamActive

/**
 * V1.4.19 -- moves every child of [oldRoot] into [newRoot] (no clone/recreate, so `<video>` elements
 * and their attached streams stay identical). Used when a re-render replaced a raw-DOM container:
 * must run synchronously in the same task as the replacement, or the browser pauses the videos.
 */
internal fun conferenceAdoptChildren(
    oldRoot: HTMLElement,
    newRoot: HTMLElement,
) {
    if (oldRoot === newRoot) return
    while (true) {
        val child = oldRoot.firstChild ?: break
        newRoot.appendChild(child)
    }
}

/** V1.2.10 -- how long (ms) the control bar stays visible after the last pointer/keyboard/touch
 * activity before [enterCall]'s auto-hide poll blends it out. Approved as specified (design review
 * "5s"). */
internal const val CONFERENCE_CONTROLS_AUTO_HIDE_MS = 5_000L

/** V1.2.10 -- [enterCall]'s auto-hide poll cadence; the SOLE trigger for re-checking whether
 * [CONFERENCE_CONTROLS_AUTO_HIDE_MS] has elapsed (mirrors [CONFERENCE_GRID_REFLOW_SWEEP_INTERVAL_MS]'s
 * own "poll, don't react to every raw event" shape immediately above). */
internal const val CONFERENCE_CONTROLS_ACTIVITY_POLL_INTERVAL_MS = 1_000L

/**
 * Security-audit fix -- debounce window [enterCall]'s `scheduleGuestHomeserverRefresh` waits after
 * the LAST `onParticipantJoined` event before actually calling `refreshGuestHomeservers`, coalescing
 * a burst of joins (e.g. a room filling to its participant cap) into one trailing RPC instead of one
 * per join -- see that function's own KDoc "DoS amplification".
 */
internal const val GUEST_HOMESERVER_REFRESH_DEBOUNCE_MS = 1_500L

/**
 * V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- what [enterCall] is CURRENTLY connected to: the
 * meeting's main LiveKit room, or a specific breakout room of it. Every RPC call [enterCall] makes
 * against [network.lapis.cloud.shared.rpc.IConferenceService]/
 * [network.lapis.cloud.shared.rpc.IConferenceRecordingService]/
 * [network.lapis.cloud.shared.rpc.IConferenceStreamingService] (roster, rename, recording, streaming,
 * guest access, end-room, remove-participant, leave-room) targets [MainRoom.room]/
 * [BreakoutRoom.parentRoom]'s id either way -- those RPC surfaces know nothing about breakout rooms
 * at all (see [network.lapis.cloud.shared.rpc.IConferenceBreakoutService] KDoc
 * "`conference_participation` stays open across a breakout excursion"). Only the ACTUAL LiveKit
 * connection (via the already-server-resolved [network.lapis.cloud.shared.domain.ConferenceJoinTokenDto])
 * differs between the two.
 */
internal sealed class ConferenceCallTarget {
    internal data class MainRoom(
        val room: ConferenceRoomDto,
    ) : ConferenceCallTarget()

    internal data class BreakoutRoom(
        val breakoutRoomId: String,
        val label: String,
        val parentRoom: ConferenceRoomDto,
    ) : ConferenceCallTarget()
}

/**
 * D10 -- the client-side connection-state machine [enterCall] renders from. [Ended] is terminal: no
 * event moves out of it (a fresh `enterCall` constructs a brand-new instance for the next call). A
 * forcibly-terminated/kicked session (server-side `endRoom`/`removeParticipant`) reaches [Ended] via
 * [ConferenceConnectionEvent.DisconnectedSignal] from BOTH [Connected] and [Reconnecting] -- see
 * [conferenceConnectionReduce] and file KDoc "D10" for the security-relevant framing. Wave 6
 * "Breakout-Räume" adds [Resolving] between those two states and [Ended] -- see that state's own
 * KDoc.
 */
internal sealed class ConferenceConnectionState {
    internal data object Disconnected : ConferenceConnectionState()

    internal data object Connecting : ConferenceConnectionState()

    internal data object Connected : ConferenceConnectionState()

    internal data object Reconnecting : ConferenceConnectionState()

    internal data class Failed(
        val reason: String,
    ) : ConferenceConnectionState()

    /**
     * V1.0 Videokonferenzen, Wave 6 "Breakout-Räume" -- entered the instant a genuine
     * `RoomEvent.Disconnected` fires (kick, meeting-end, breakout assignment, or recall -- all
     * INDISTINGUISHABLE at the LiveKit transport layer) while this screen asks the server, via
     * `resolvePostDisconnectDestination`, what this disconnect actually means. Non-terminal in the
     * type system but effectively a dead end for THIS `enterCall` invocation: the only two things
     * that ever happen next are (a) `transition(ResolvedAsEnded)` -> [Ended], the pre-Wave-6 kicked/
     * ended path unchanged, or (b) this invocation is abandoned outright in favor of a BRAND NEW
     * `enterCall(...)` call for the resolved destination (main room or a specific breakout room),
     * which owns its OWN fresh state machine starting at [Disconnected]. Deliberately ONE new state
     * rather than a second "SwitchingRoom" state -- once an invocation decides "this disconnect means
     * relocate, not end", it hands off to a brand-new `enterCall` call; the OLD invocation's state
     * machine has no further use for a "switching" state of its own (its polling loops already
     * stopped, see the `isLive()` guard those loops share, and nothing reads its `connectionState`
     * again once a new `enterCall` has taken over the panel).
     */
    internal data object Resolving : ConferenceConnectionState()

    internal data object Ended : ConferenceConnectionState()
}

/** D10 -- events [enterCall] feeds into [conferenceConnectionReduce]. */
internal sealed class ConferenceConnectionEvent {
    internal data object ConnectRequested : ConferenceConnectionEvent()

    internal data object ConnectSucceeded : ConferenceConnectionEvent()

    internal data class ConnectFailed(
        val reason: String,
    ) : ConferenceConnectionEvent()

    /** `RoomEvent.Reconnecting`. */
    internal data object ReconnectingSignal : ConferenceConnectionEvent()

    /** `RoomEvent.Reconnected`. */
    internal data object ReconnectedSignal : ConferenceConnectionEvent()

    /** `RoomEvent.Disconnected` -- kick, room-end, or genuine network death; this is the ONE event
     * that must be able to reach [ConferenceConnectionState.Ended] from every non-terminal state. */
    internal data object DisconnectedSignal : ConferenceConnectionEvent()

    /** Local "Verlassen"/"Für alle beenden" click. */
    internal data object UserLeft : ConferenceConnectionEvent()

    /**
     * V1.0 Videokonferenzen, Wave 6 -- fired once `resolvePostDisconnectDestination` has determined a
     * [ConferenceConnectionState.Resolving] instance's disconnect really does mean "the meeting is
     * over for this screen" (parent room inactive, or no live breakout/main-room re-entry possible)
     * -- reaches the SAME [ConferenceConnectionState.Ended] state and the SAME `returnToLobby`/
     * `notifyInfo` path [DisconnectedSignal] reached directly before this wave.
     */
    internal data object ResolvedAsEnded : ConferenceConnectionEvent()
}

/**
 * V1.0 Videokonferenzen, Wave 6 -- `true` only for [ConferenceConnectionState.Connected]/
 * [ConferenceConnectionState.Reconnecting], the two states in which a background poll against THIS
 * `enterCall` invocation's own room is still meaningful.
 *
 * **Regression this function's own Wave 6 fix introduced, found and fixed by a later live user
 * report (own video tile never appeared) -- see `sweepGridReflow`'s own comment for the full
 * mechanism.** Wave 6 changed `pollInFlightRecordingStatus`/`pollInFlightStreamStatus`/
 * `sweepGridReflow`'s loop guards from the pre-Wave-6 `connectionState !is Ended` to THIS function,
 * to stop those loops spinning (wasted RPC calls, semantically wrong for a breakout room's target
 * LiveKit room, which is never recorded/streamed, see
 * [network.lapis.cloud.shared.rpc.IConferenceBreakoutService] KDoc "DSGVO/transparency") during
 * [ConferenceConnectionState.Resolving]. But every one of those loops is launched via
 * `AppScope.launch { ... }` BEFORE the connect flow even starts (`connectionState` is still
 * [ConferenceConnectionState.Disconnected] at that point) -- since each loop's OUTER `while`
 * condition was ALSO switched to this function, every one of them read `false` on its very FIRST
 * check and exited immediately, never running even once, for the entire lifetime of EVERY call,
 * from Wave 6 onward. Fixed by restoring the outer loop condition to `!is Ended` (so the loop
 * starts immediately and survives through `Resolving`) while using THIS function only to gate the
 * WORK inside each tick -- which is what Wave 6 actually needed, without disabling the loops
 * themselves. All four affected loops (the three above plus the V1.2.10 controls-auto-hide sweep,
 * which copied the same broken shape) now follow that corrected pattern.
 */
internal fun ConferenceConnectionState.isLive(): Boolean =
    this is ConferenceConnectionState.Connected || this is ConferenceConnectionState.Reconnecting

/**
 * V1.4.20 -- whether this state counts as "a call may still be alive" for the "new version
 * available" hint ([ConferenceCallPresence]): [ConferenceConnectionState.Connecting], [Connected],
 * [Reconnecting] and (conservatively) [Resolving] -- after a transport disconnect the call can still
 * be resumed via a breakout hand-off, and a "Neu laden" click must not end it unannounced. Broader
 * than [isLive], which deliberately gates background polling and excludes both Connecting and
 * Resolving.
 */
internal fun ConferenceConnectionState.countsAsLiveCall(): Boolean =
    this is ConferenceConnectionState.Connecting ||
        this is ConferenceConnectionState.Connected ||
        this is ConferenceConnectionState.Reconnecting ||
        this is ConferenceConnectionState.Resolving

/**
 * D10 -- the ONE place a transition happens. Unlisted (state, event) pairs are ignored (return the
 * SAME state) rather than throwing -- a duplicate/out-of-order LiveKit push (e.g. a late
 * `DisconnectedSignal` arriving after the user already clicked "Verlassen") must never crash this
 * screen. [ConferenceConnectionState.Ended] is terminal: every branch of its own `when` returns
 * `current` unconditionally.
 */
internal fun conferenceConnectionReduce(
    current: ConferenceConnectionState,
    event: ConferenceConnectionEvent,
): ConferenceConnectionState =
    when (current) {
        is ConferenceConnectionState.Disconnected ->
            when (event) {
                is ConferenceConnectionEvent.ConnectRequested -> ConferenceConnectionState.Connecting
                else -> current
            }
        is ConferenceConnectionState.Connecting ->
            when (event) {
                is ConferenceConnectionEvent.ConnectSucceeded -> ConferenceConnectionState.Connected
                is ConferenceConnectionEvent.ConnectFailed -> ConferenceConnectionState.Failed(event.reason)
                is ConferenceConnectionEvent.UserLeft -> ConferenceConnectionState.Ended
                else -> current
            }
        is ConferenceConnectionState.Connected ->
            when (event) {
                is ConferenceConnectionEvent.ReconnectingSignal -> ConferenceConnectionState.Reconnecting
                // Wave 6: CHANGED from a direct -> Ended transition -- see
                // [ConferenceConnectionState.Resolving] KDoc. `UserLeft` (a local "Verlassen"/"Für
                // alle beenden"/"Zurück zum Hauptraum" click) is DELIBERATELY untouched: those
                // handlers call `session.disconnect()` + the relevant RPC + `transition(UserLeft)`
                // themselves, synchronously, bypassing `onDisconnected`'s ambiguity entirely by
                // design -- a local leave is never something this screen needs to ask the server
                // "what does this mean" about.
                is ConferenceConnectionEvent.DisconnectedSignal -> ConferenceConnectionState.Resolving
                is ConferenceConnectionEvent.UserLeft -> ConferenceConnectionState.Ended
                else -> current
            }
        is ConferenceConnectionState.Reconnecting ->
            when (event) {
                is ConferenceConnectionEvent.ReconnectedSignal -> ConferenceConnectionState.Connected
                // Wave 6: CHANGED from a direct -> Ended transition -- see the identical comment on
                // the `Connected` branch above.
                is ConferenceConnectionEvent.DisconnectedSignal -> ConferenceConnectionState.Resolving
                is ConferenceConnectionEvent.UserLeft -> ConferenceConnectionState.Ended
                else -> current
            }
        is ConferenceConnectionState.Failed ->
            when (event) {
                is ConferenceConnectionEvent.UserLeft -> ConferenceConnectionState.Ended
                else -> current
            }
        // Wave 6: the ONLY way out of Resolving -- see [ConferenceConnectionState.Resolving] KDoc.
        // Any other event (e.g. a stray ReconnectingSignal arriving late) is ignored, same "unlisted
        // pairs are ignored" discipline every other branch here already follows.
        is ConferenceConnectionState.Resolving ->
            when (event) {
                is ConferenceConnectionEvent.ResolvedAsEnded -> ConferenceConnectionState.Ended
                else -> current
            }
        is ConferenceConnectionState.Ended -> current
    }

/**
 * V1.2.9 Vollbildmodus -- der Zustand, aus dem [ConferenceScreen.kt]'s `enterCall#applyPanelVisibility`
 * unconditional rendert. Getrennte `normal*`/`fullscreen*`-Flags PRO ABSICHT (Jobs' Auflösung des
 * Raskin/Duarte-Streits): Normalmodus- und Vollbild-Zustand sind unabhängige Absichten desselben
 * Nutzers, kein gemeinsames Flag -- ABER innerhalb jedes Kontexts muss der jeweilige Button-Zustand
 * (`.active`) den Panel-Zustand IMMER korrekt widerspiegeln (Raskins Bedingung, nicht verhandelbar).
 * V1.2.10 ergänzt zwei weitere, ebenfalls modus-übergreifende Felder: [moreOpen] (das "Mehr"-Blatt
 * hat kein Normal-/Vollbild-Doppel, es existiert nur außerhalb des Vollbilds -- siehe
 * `applyPanelVisibility`'s eigene "im Vollbild ausgeblendet"-Logik) und [controlsVisible]
 * (Auto-Hide der Steuerleiste, generell, nicht nur im Vollbild -- iOS Safari hat keine
 * Fullscreen-API, siehe `fullscreenApiAvailable`).
 */
internal data class ConferencePanelState(
    val fullscreen: Boolean = false,
    val normalRosterOpen: Boolean = true, // D8: Bestandsverhalten unverändert offen
    val normalChatOpen: Boolean = false, // heutiges chatOpen-Default
    val fullscreenRosterOpen: Boolean = false,
    val fullscreenChatOpen: Boolean = false,
    val controlsVisible: Boolean = true, // V1.2.10
    val moreOpen: Boolean = false,
    /** V1.9.184 -- the settings panel (the device block) that the gear of the bar opens; never open together with the "Mehr" sheet. */
    val settingsOpen: Boolean = false,
    /** V1.9.25 -- the viewport is below [CONFERENCE_NARROW_VIEWPORT_MEDIA_MAX_WIDTH]: chat and the voting panel are bottom sheets and exclude each other. */
    val narrow: Boolean = false,
    /** V1.9.25 -- the voting panel ("Abstimmen"), per context like roster/chat; unlike them it STAYS open on entering fullscreen (the right to vote must not vanish). */
    val normalVotingOpen: Boolean = false,
    val fullscreenVotingOpen: Boolean = false,
    /** V1.9.25 -- what keeps the voting panel (and, for [ConferenceVotingLock.RECEIPT], the leave buttons) from being closed. */
    val votingLock: ConferenceVotingLock = ConferenceVotingLock.NONE,
    /** V1.9.25 -- ids of the elections whose arrival already opened the panel once. Ids only: never a title, a choice or a receipt. */
    val autoOpenedVotingIds: Set<String> = emptySet(),
)

/**
 * V1.9.25 -- why the voting panel cannot be closed: [BOOTH] while the booth is open (nothing is lost by leaving, but an open booth is
 * not abandoned by accident), [RECEIPT] while a receipt of a secret ballot is on screen (the one place its code exists).
 */
internal enum class ConferenceVotingLock {
    NONE,
    BOOTH,

    /** V1.9.26 -- the ballot request is in flight: the leave buttons are locked, because the receipt of that very request would have no place to appear. */
    CASTING,
    RECEIPT,
    ;

    /** The leave buttons stay disabled (and say why) while a receipt is on screen or a ballot request is still running. */
    fun blocksLeaving(): Boolean = this == CASTING || this == RECEIPT
}

/**
 * `theme.css` turns the roster and chat panels into full-screen `position: fixed` bottom sheets below this
 * width (`@media (max-width: 767.98px)`); keep both in sync.
 */
internal const val CONFERENCE_NARROW_VIEWPORT_MEDIA_MAX_WIDTH = "767.98px"

/**
 * Initial [ConferencePanelState] for the viewport the call opens in.
 *
 * On wide screens the roster keeps its historical default (open, D8: existing behaviour unchanged). On narrow
 * screens it starts CLOSED: there the roster is a full-screen fixed overlay (see
 * `CONFERENCE_NARROW_VIEWPORT_MEDIA_MAX_WIDTH`), so an open roster hid every video tile behind a mostly empty
 * white page until the participant found the roster toggle -- found while testing the Android app's WebView on
 * a real phone (2026-09-19). The participants button in the control bar still opens it on demand.
 */
internal fun conferenceInitialPanelState(narrowViewport: Boolean): ConferencePanelState =
    ConferencePanelState(normalRosterOpen = !narrowViewport, narrow = narrowViewport)

/** V1.2.9 -- Events in [conferencePanelReduce]. [FullscreenEntered]/[FullscreenExited] werden
 * AUSSCHLIESSLICH vom `fullscreenchange`-Listener gefeuert, niemals vom Klick-Handler direkt --
 * siehe file KDoc "D5"-Analogie zu [conferenceConnectionReduce]. V1.2.10 ergänzt drei Events für
 * die mobil-optimierte Steuerleiste: [MoreToggled] (Klick auf den "Mehr"-Knopf), [PointerActivity]
 * (Zeiger-/Tastatur-/Touch-Aktivität -- blendet eine ausgeblendete Leiste wieder ein) und
 * [InactivityElapsed] (periodischer Poll stellt fest, dass die Inaktivitäts-Frist abgelaufen ist --
 * blendet die Leiste aus, außer das "Mehr"-Blatt ist gerade offen). */
internal sealed class ConferencePanelEvent {
    internal data object FullscreenEntered : ConferencePanelEvent()

    internal data object FullscreenExited : ConferencePanelEvent()

    internal data object RosterToggled : ConferencePanelEvent()

    internal data object ChatToggled : ConferencePanelEvent()

    internal data object MoreToggled : ConferencePanelEvent() // V1.2.10

    /** V1.9.184 -- click on the gear at the start of the bar. */
    internal data object SettingsToggled : ConferencePanelEvent()

    internal data object PointerActivity : ConferencePanelEvent() // V1.2.10

    internal data object InactivityElapsed : ConferencePanelEvent() // V1.2.10

    /** V1.9.25 -- click on the "Abstimmen" toggle. */
    internal data object VotingToggled : ConferencePanelEvent()

    /** V1.9.25 -- an election arrived in the room (never fired for one that was already open when the call started). */
    internal data class VotingAutoOpen(
        val electionId: String,
    ) : ConferencePanelEvent()

    /** V1.9.25 -- the booth/receipt lock changed (set by the panel, never by a click). */
    internal data class VotingLockChanged(
        val lock: ConferenceVotingLock,
    ) : ConferencePanelEvent()

    /** V1.9.25 -- the viewport crossed [CONFERENCE_NARROW_VIEWPORT_MEDIA_MAX_WIDTH]. */
    internal data class ViewportChanged(
        val narrow: Boolean,
    ) : ConferencePanelEvent()
}

/**
 * V1.2.9 -- der EINE Ort, an dem sich [ConferencePanelState] ändert. `FullscreenEntered` setzt BEIDE
 * Vollbild-Flags zurück auf `false` (saubere Bildfläche beim Eintritt, kein "Erinnern" der letzten
 * Vollbild-Session) und lässt die `normal*`-Flags unangetastet. `FullscreenExited` stellt exakt den
 * Normalmodus-Zustand von vor dem Eintritt wieder her, weil `normal*` während der gesamten
 * Vollbild-Episode nie verändert wurde. Idempotent: ein zweiter `FullscreenEntered`/`FullscreenExited`
 * auf bereits passendem `fullscreen`-Wert gibt `current` unverändert zurück (schützt gegen doppelt
 * gefeuerte `fullscreenchange`-Events, z.B. Chrome + andere Browser-Eigenheiten).
 *
 * V1.2.10: jede Zustandsänderung, die eine Nutzeraktion widerspiegelt (Fullscreen-Wechsel,
 * Roster-/Chat-/Mehr-Toggle), setzt zugleich `controlsVisible = true` -- eine Interaktion mit der
 * Leiste selbst ist immer auch "Aktivität", die die Auto-Hide-Frist zurücksetzt. [PointerActivity]
 * ist ein No-op, wenn die Leiste bereits sichtbar ist (idempotent, verhindert unnötige Re-Renders
 * bei jedem einzelnen `pointermove`). [InactivityElapsed] ist ein No-op, solange das "Mehr"-Blatt
 * offen ist (eine offene Offenlegung darf der Steuerleiste nicht unter den Füßen wegblenden) oder
 * die Leiste bereits ausgeblendet ist.
 */
internal fun conferencePanelReduce(
    current: ConferencePanelState,
    event: ConferencePanelEvent,
): ConferencePanelState =
    when (event) {
        is ConferencePanelEvent.FullscreenEntered ->
            if (current.fullscreen) {
                current
            } else {
                current.copy(
                    fullscreen = true,
                    fullscreenRosterOpen = false,
                    fullscreenChatOpen = false,
                    // V1.9.25: the voting panel is carried into fullscreen (the right to vote must not vanish)
                    fullscreenVotingOpen = current.normalVotingOpen,
                    moreOpen = false,
                    settingsOpen = false,
                    controlsVisible = true,
                )
            }
        is ConferencePanelEvent.FullscreenExited ->
            if (!current.fullscreen) {
                current
            } else {
                // V1.9.25: a booth opened in fullscreen must not vanish on leaving it
                current.copy(fullscreen = false, controlsVisible = true, normalVotingOpen = current.fullscreenVotingOpen)
            }
        is ConferencePanelEvent.RosterToggled ->
            // V1.9.25: a full-screen sheet over a receipt would hide it
            if (!current.rosterVisible() && current.narrow && current.votingLock.blocksLeaving()) {
                current
            } else if (current.fullscreen) {
                current.copy(fullscreenRosterOpen = !current.fullscreenRosterOpen, controlsVisible = true)
            } else {
                current.copy(normalRosterOpen = !current.normalRosterOpen, controlsVisible = true)
            }
        is ConferencePanelEvent.ChatToggled -> reduceChatToggled(current)
        is ConferencePanelEvent.MoreToggled ->
            if (!current.moreOpen && current.narrow && current.votingLock.blocksLeaving()) {
                current
            } else {
                // V1.9.184: the two sheets never stand open together
                current.copy(moreOpen = !current.moreOpen, settingsOpen = false, controlsVisible = true)
            }
        is ConferencePanelEvent.SettingsToggled ->
            if (!current.settingsOpen && current.narrow && current.votingLock.blocksLeaving()) {
                current
            } else {
                current.copy(settingsOpen = !current.settingsOpen, moreOpen = false, controlsVisible = true)
            }
        is ConferencePanelEvent.PointerActivity ->
            if (current.controlsVisible) current else current.copy(controlsVisible = true)
        is ConferencePanelEvent.InactivityElapsed ->
            // V1.9.25: with a receipt on screen the bar (with the blocked leave button and its reason) stays
            if (current.moreOpen || current.settingsOpen || !current.controlsVisible || current.votingLock.blocksLeaving()) {
                current
            } else {
                current.copy(controlsVisible = false)
            }
        is ConferencePanelEvent.VotingToggled -> reduceVotingToggled(current)
        is ConferencePanelEvent.VotingAutoOpen -> reduceVotingAutoOpen(current, event.electionId)
        is ConferencePanelEvent.VotingLockChanged ->
            when {
                current.votingLock == event.lock -> current
                // a receipt or booth is up: the bar with the blocked leave button (and its reason) must not be hidden
                event.lock != ConferenceVotingLock.NONE -> current.copy(votingLock = event.lock, controlsVisible = true)
                else -> current.copy(votingLock = event.lock)
            }
        is ConferencePanelEvent.ViewportChanged -> reduceViewportChanged(current, event.narrow)
    }

/** Chat toggled. On a narrow screen chat and the voting panel are both bottom sheets: opening one closes the other -- unless the voting panel is locked. */
private fun reduceChatToggled(current: ConferencePanelState): ConferencePanelState {
    val opening = !current.chatVisible()
    if (opening && current.narrow && current.votingVisible()) {
        if (current.votingLock != ConferenceVotingLock.NONE) return current
        return current.withVotingOpen(false).withChatOpen(true).copy(controlsVisible = true)
    }
    return current.withChatOpen(opening).copy(controlsVisible = true)
}

private fun reduceVotingToggled(current: ConferencePanelState): ConferencePanelState {
    val open = current.votingVisible()
    // a booth or a receipt is not closed by a click on the toggle
    if (open && current.votingLock != ConferenceVotingLock.NONE) return current
    val opening = !open
    val next = current.withVotingOpen(opening)
    return (if (opening && current.narrow) next.withChatOpen(false) else next).copy(controlsVisible = true)
}

/**
 * An election arrived. Opens the panel once per election id -- and never on a narrow screen (a sheet would cover the call), never
 * while a booth or receipt is up, never when it is open anyway. On a narrow screen or under a lock the id is NOT remembered: the
 * member was not told, so a later look is not "already seen" (the live-region announcement and the badge still tell them).
 */
private fun reduceVotingAutoOpen(
    current: ConferencePanelState,
    electionId: String,
): ConferencePanelState =
    when {
        current.narrow || current.votingLock != ConferenceVotingLock.NONE -> current
        electionId in current.autoOpenedVotingIds -> current
        current.votingVisible() -> current.copy(autoOpenedVotingIds = current.autoOpenedVotingIds + electionId)
        else ->
            current
                .withVotingOpen(true)
                .copy(autoOpenedVotingIds = current.autoOpenedVotingIds + electionId, controlsVisible = true)
    }

private fun reduceViewportChanged(
    current: ConferencePanelState,
    narrow: Boolean,
): ConferencePanelState {
    if (current.narrow == narrow) return current
    var next = current.copy(narrow = narrow)
    if (narrow) {
        // chat and the voting panel exclude each other on a narrow screen: the voting panel wins (it may be locked)
        if (next.normalChatOpen && next.normalVotingOpen) next = next.copy(normalChatOpen = false)
        if (next.fullscreenChatOpen && next.fullscreenVotingOpen) next = next.copy(fullscreenChatOpen = false)
    }
    return next
}

private fun ConferencePanelState.withVotingOpen(open: Boolean): ConferencePanelState =
    if (fullscreen) copy(fullscreenVotingOpen = open) else copy(normalVotingOpen = open)

private fun ConferencePanelState.withChatOpen(open: Boolean): ConferencePanelState =
    if (fullscreen) copy(fullscreenChatOpen = open) else copy(normalChatOpen = open)

internal fun ConferencePanelState.rosterVisible(): Boolean = if (fullscreen) fullscreenRosterOpen else normalRosterOpen

internal fun ConferencePanelState.chatVisible(): Boolean = if (fullscreen) fullscreenChatOpen else normalChatOpen

/** V1.9.25 -- the voting panel in the active context. */
internal fun ConferencePanelState.votingVisible(): Boolean = if (fullscreen) fullscreenVotingOpen else normalVotingOpen

/** V1.2.9 -- reine Ableitung für die Rail-Stapel-CSS-Klassen im Vollbild (D10). Außerhalb des
 * Vollbilds bedeutungslos (die Rail existiert nur dort), aber bewusst nicht auf `fullscreen`
 * gegated -- der Aufrufer entscheidet, ob er das Ergebnis anwendet. Nur EIN Panel offen -> es nimmt
 * die volle Höhe ein (railOccupied, weder capped noch flexible); BEIDE offen -> Roster wird auf 40%
 * gedeckelt (rosterCapped) und Chat füllt den Rest flexibel (chatFlexible).
 */
internal data class ConferenceRailLayout(
    val rosterCapped: Boolean,
    val chatFlexible: Boolean,
    val railOccupied: Boolean,
    /** V1.9.25 -- how much of the rail the voting panel takes; [ConferenceVotingRailShare.NONE] when it is closed. */
    val votingShare: ConferenceVotingRailShare = ConferenceVotingRailShare.NONE,
    /** V1.9.25 -- with all three panels open the roster is held to 30% instead of 40%. */
    val rosterCap30: Boolean = false,
)

/** V1.9.25 -- the voting panel's share of the fullscreen rail: alone [FULL]; with one other panel [MAJOR_60]; with both at least [MIN_40]. */
internal enum class ConferenceVotingRailShare { NONE, FULL, MAJOR_60, MIN_40 }

internal fun conferenceRailLayout(state: ConferencePanelState): ConferenceRailLayout {
    val rosterOpen = state.rosterVisible()
    val chatOpen = state.chatVisible()
    if (state.votingVisible()) {
        // the voting panel is on the rail: the old 40/60 split between roster and chat does not apply
        val others = listOf(rosterOpen, chatOpen).count { it }
        return ConferenceRailLayout(
            rosterCapped = false,
            chatFlexible = false,
            railOccupied = true,
            votingShare =
                when (others) {
                    0 -> ConferenceVotingRailShare.FULL
                    1 -> ConferenceVotingRailShare.MAJOR_60
                    else -> ConferenceVotingRailShare.MIN_40
                },
            rosterCap30 = others == 2,
        )
    }
    return ConferenceRailLayout(
        rosterCapped = rosterOpen && chatOpen,
        chatFlexible = rosterOpen && chatOpen,
        railOccupied = rosterOpen || chatOpen,
    )
}
