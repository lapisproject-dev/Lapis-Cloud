package network.lapis.cloud.client.livekit

import io.kvision.utils.obj
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import network.lapis.cloud.client.NoiseSuppressionAssets
import network.lapis.cloud.client.NoiseSuppressionChain
import network.lapis.cloud.client.NoiseSuppressionDiagnostics
import network.lapis.cloud.client.NoiseSuppressionFailure
import network.lapis.cloud.client.NoiseSuppressionStageException
import network.lapis.cloud.client.NoiseSuppressionUnavailable
import network.lapis.cloud.client.PresenceEvent
import network.lapis.cloud.client.PresenceTracker
import network.lapis.cloud.client.encounter.EncounterReactionWire
import network.lapis.cloud.client.failureOf
import network.lapis.cloud.client.isPresenceCountable
import network.lapis.cloud.shared.domain.CONFERENCE_HANDS_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.CONFERENCE_HANDS_TOPIC
import network.lapis.cloud.shared.domain.CONFERENCE_MODERATION_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.CONFERENCE_MODERATION_TOPIC
import network.lapis.cloud.shared.domain.CONFERENCE_REACTION_TOPIC
import network.lapis.cloud.shared.domain.CONFERENCE_TIMER_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.CONFERENCE_TIMER_TOPIC
import network.lapis.cloud.shared.domain.ConferenceChatMessage
import network.lapis.cloud.shared.domain.ConferenceHandQueueDto
import network.lapis.cloud.shared.domain.ConferenceReaction
import network.lapis.cloud.shared.domain.ConferenceTimerDto
import network.lapis.cloud.shared.domain.ConferenceTurnServer
import network.lapis.cloud.shared.domain.ENCOUNTER_BELL_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_BELL_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_BLESSING_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_FLOOR_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_FLOOR_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_REACTION_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_RECORDING_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_RECORDING_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_SEAT_NUDGE_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_VIDEO_BUBBLE_FPS
import network.lapis.cloud.shared.domain.ENCOUNTER_VIDEO_BUBBLE_HEIGHT_PX
import network.lapis.cloud.shared.domain.ENCOUNTER_VIDEO_BUBBLE_MAX_BITRATE
import network.lapis.cloud.shared.domain.ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX
import network.lapis.cloud.shared.domain.ENCOUNTER_VIDEO_BUBBLE_WIDTH_PX
import network.lapis.cloud.shared.domain.EVENT_CAPTURE_ASK_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.EVENT_CAPTURE_ASK_TOPIC
import network.lapis.cloud.shared.domain.EVENT_CAPTURE_COUNT_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.EVENT_CAPTURE_COUNT_TOPIC
import network.lapis.cloud.shared.domain.EVENT_CAPTURE_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.EVENT_CAPTURE_TOPIC
import network.lapis.cloud.shared.domain.EncounterFloorSignal
import network.lapis.cloud.shared.domain.EncounterMapPacket
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.EncounterReaction
import network.lapis.cloud.shared.domain.EncounterRecordingSignal
import network.lapis.cloud.shared.domain.EventCaptureConsentCountDto
import network.lapis.cloud.shared.domain.EventCaptureLiveDto
import network.lapis.cloud.shared.domain.NoteBlockBroadcastDto
import network.lapis.cloud.shared.domain.ROOM_POLL_TOPIC
import network.lapis.cloud.shared.domain.WhiteboardStrokeWireDto
import network.lapis.cloud.shared.domain.encounterFloorPacket
import network.lapis.cloud.shared.domain.encounterMapPacket
import network.lapis.cloud.shared.domain.encounterProximityPacket
import network.lapis.cloud.shared.domain.encounterRecordingPacket
import network.lapis.cloud.shared.domain.eventCaptureAskPacket
import network.lapis.cloud.shared.domain.eventCaptureCountPacket
import network.lapis.cloud.shared.domain.eventCapturePacket
import network.lapis.cloud.shared.domain.isStructurallyValid
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import kotlin.js.Promise
import kotlin.js.unsafeCast

private external interface PublishDataOptions {
    var reliable: Boolean?
    var topic: String?
}

/** V1.3.x Geräteauswahl -- the ONE place `livekit-client`'s three `MediaDeviceKind` string literals
 * ("audioinput"/"videoinput"/"audiooutput") are named on the Kotlin side, mirroring `LiveKitJs.kt`
 * file KDoc "device-kind strings, never MediaDeviceKind". [jsKind] is passed verbatim to every
 * [Room.getLocalDevices]/[Room.getActiveDevice]/[Room.switchActiveDevice] call. */
enum class ConferenceDeviceKind(
    val jsKind: String,
) {
    MICROPHONE("audioinput"),
    CAMERA("videoinput"),
    SPEAKER("audiooutput"),
}

/** V1.3.x Geräteauswahl -- Kotlin-side mirror of `livekit-client`'s `MediaDeviceFailure` string
 * enum (see `LiveKitJs.kt`'s `MediaDeviceFailure` KDoc), plus [OTHER] as the catch-all for both a
 * genuinely un-classifiable `getUserMedia`/`DOMException` AND [MediaDeviceFailure.getFailure]
 * returning `null` outright -- see [LiveKitRoomSession.classifyDeviceFailure]. */
enum class ConferenceDeviceFailure { PERMISSION_DENIED, NOT_FOUND, DEVICE_IN_USE, OTHER }

/** V1.9.365 -- why the video bubble at a table did not start: the three device failures, "the picture is larger than a bubble may be", or anything else. */
enum class TableCameraFailure { PERMISSION_DENIED, NOT_FOUND, DEVICE_IN_USE, TOO_LARGE, OTHER }

/** V1.3.x Geräteauswahl -- one enumerable device, as `ConferenceScreen.kt`'s device dropdowns need
 * it. [rawLabel] is the browser-reported device name (e.g. "Iraklis iPhone-Mikrofon") -- SECURITY:
 * this is display-only, it must NEVER be written to `localStorage`, a log, an RPC, or a chat/error
 * message, only [deviceId] is ever persisted (see
 * `ConferenceScreen.kt`'s own device-selection wiring, and the Security-Audit-Prüfliste in this
 * wave's plan). */
data class ConferenceDeviceOption(
    val deviceId: String,
    val rawLabel: String,
)

/**
 * V1.4.19 -- drops device options whose [ConferenceDeviceOption.deviceId] is blank. Browsers return
 * `""` for every `deviceId` from `enumerateDevices()` until camera/microphone permission was granted;
 * offering, persisting or `exact`-constraining such an entry is meaningless and breaks LiveKit's
 * later `setCameraEnabled`/`setMicrophoneEnabled` calls. Order of the remaining entries is preserved.
 */
internal fun conferenceUsableDeviceOptions(raw: List<ConferenceDeviceOption>): List<ConferenceDeviceOption> =
    raw.filter { it.deviceId.isNotBlank() }

/** V1.9.169 -- [ofKind] (all entries of one kind the browser returned) split into the usable options and the raw count. */
internal fun conferenceDeviceEnumeration(ofKind: List<ConferenceDeviceOption>): DeviceEnumeration =
    DeviceEnumeration(conferenceUsableDeviceOptions(ofKind), ofKind.size)

/** V1.9.169 -- the usable device options of one kind plus the total number of entries the browser returned (see `listDevicesWithRawCount`). */
data class DeviceEnumeration(
    val usable: List<ConferenceDeviceOption>,
    val rawCount: Int,
)

/**
 * Connection-level failure kinds `ConferenceScreen.kt` needs to distinguish, mirroring the
 * established [ConferenceDeviceFailure] pattern: the ONE place a raw LiveKit/WebRTC error becomes
 * a translatable, non-technical Kotlin value. Never carries the raw `e.message` onward --
 * SECURITY: the previous generic `guarded {}` fallback in `AppState.kt` surfaced an untranslated
 * SDK/browser internal string straight into a user-visible toast.
 */
enum class ConferenceConnectFailure {
    /** Media transport could not be established, NOT EVEN over a forced TURN relay -- the symptom
     * an ELB board member reported 2026-09-10. Most likely cause: a restrictive browser privacy
     * setting (Brave Shields / fingerprinting protection) or a network that blocks WebRTC. */
    RELAY_EXHAUSTED,

    /** Every other connection failure (auth rejected, signalling unreachable, aborted). */
    OTHER,
}

/**
 * `livekit-client`'s own `ConnectionErrorReason` numeric enum, read off a rejected
 * `Room.connect(...)` error via [connectionErrorReasonOf] -- the same "classify a raw JS error
 * locally" discipline [LiveKitRoomSession.classifyDeviceFailure] already established.
 * Verified against `dist/src/room/errors.d.ts`:
 * `NotAllowed=0, ServerUnreachable=1, InternalError=2, Cancelled=3, LeaveRequest=4, Timeout=5,
 * WebSocket=6, ServiceNotFound=7`.
 *
 * [conferenceShouldRetryOverRelay] is `true` ONLY for the two reasons a forced relay path could
 * plausibly repair:
 * - `InternalError (2)` -- what `ensurePCTransportConnection` throws on its 15 s
 *   `peerConnectionTimeout` (`ConnectionError.internal('could not establish pc connection')`),
 *   i.e. the ICE-never-established case this whole wave exists for.
 * - `Timeout (5)`.
 * - `null` (reason unreadable -- a non-`ConnectionError` throwable) is treated as retryable on
 *   purpose: a missed retry costs a still-broken call, a superfluous one costs 15 s.
 *
 * Deliberately `false` for `NotAllowed (0)` (bad/expired token -- relay cannot help, and retrying
 * would double the wait before the user sees a truthful error), `Cancelled (3)`/`LeaveRequest (4)`
 * (the user or the server already ended this attempt), and `ServerUnreachable (1)`/`WebSocket (6)`/
 * `ServiceNotFound (7)` (SIGNALLING-layer failures -- signalling runs over WSS through the reverse
 * proxy and never touches ICE at all, so an ICE transport policy is irrelevant to them).
 */
internal fun conferenceShouldRetryOverRelay(connectionErrorReason: Int?): Boolean =
    connectionErrorReason == null || connectionErrorReason == 2 || connectionErrorReason == 5

/** Reads `ConnectionError.reason` off a rejected `Room.connect` error, `null` if absent/non-numeric. */
private fun connectionErrorReasonOf(error: dynamic): Int? = (error?.reason as? Int)

/**
 * Result of one [LiveKitRoomSession.attemptConnect] call -- deliberately NOT `Int?`. A plain `Int?`
 * return collided `null`-for-success (the happy path) with `null`-for-"failed, reason unreadable"
 * (a rejection [connectionErrorReasonOf] cannot read a numeric `.reason` off, which real
 * `livekit-client` 2.21.0 throwables routinely are -- `UnsupportedServer`, `NegotiationError`,
 * `DeviceUnsupportedError`, `SignalReconnectError`, or any raw `TypeError`/`DOMException` a
 * privacy-hardened browser's WebRTC stack throws, exactly the class of failure this whole wave
 * exists for). That collision made every genuinely-unreadable failure silently read as success one
 * level up in [LiveKitRoomSession.connect] -- see this type's introduction, audit finding
 * "Sentinel-Kollision".
 */
internal sealed interface ConnectAttemptResult {
    /** `room.connect(...)` resolved; [LiveKitRoomSession.room] now points at the connected [Room]. */
    data object Success : ConnectAttemptResult

    /** `room.connect(...)` rejected. [reason] is `null` when the rejection carried no readable
     * numeric [ConnectionErrorReason] -- itself a real, expected outcome (see this interface's own
     * KDoc), never to be confused with [Success]. */
    data class Failed(
        val reason: Int?,
    ) : ConnectAttemptResult
}

/**
 * V1.0 Videokonferenzen (Kleinsitzung), Wave 1 -- owns exactly one [Room] and turns its
 * callback-shaped JS event stream into idiomatic Kotlin callbacks + `suspend` functions. This is the
 * ONLY place in the client where a raw `dynamic` value coming out of `livekit-client` is unwrapped
 * (via [kotlin.js.unsafeCast] -- see `LiveKitJs.kt` file KDoc for why plain `as`/`as?` cannot be used
 * against these `external interface` types) -- `ConferenceScreen.kt` only ever sees the typed
 * [Track]/[TrackPublication]/`String` identity values this class hands it.
 *
 * **Roster-seeding gotcha** (this wave's plan, "Three client gotchas"): `RoomEvent.ParticipantConnected`
 * does NOT fire for participants already in the room at the moment [connect] resolves. [connect]
 * therefore iterates [Room.remoteParticipants] itself, right after the underlying `room.connect(...)`
 * promise resolves, and fires [onParticipantJoined] once per already-present participant -- exactly
 * the same callback a LATER join fires through the ordinary `ParticipantConnected` event. Any already-
 * published track for those participants still arrives the ordinary way, through `TrackSubscribed`,
 * once LiveKit's default auto-subscribe completes -- this class does not special-case that.
 *
 * **Local self-view** ([onLocalVideoTrack]): `LocalParticipant.setCameraEnabled` resolves to a
 * `LocalTrackPublication` typed as `dynamic` in `LiveKitJs.kt` on purpose (see that file's KDoc "only
 * what a concrete call site needs") -- [setCamera] pulls the one field it needs (`.track`) off that
 * dynamic value directly, rather than growing the pinned external-interface surface for a single
 * field only this method touches.
 *
 * **Recording signal** (V1.0 Wave 2 "Aufzeichnung"): [onRecordingStatusChanged] is invoked BOTH (a)
 * on every `RoomEvent.RecordingStatusChanged` push from LiveKit for the lifetime of the connection,
 * AND (b) exactly once, synchronously, right after [connect]'s underlying `room.connect(...)`
 * promise resolves, with [Room.isRecording]'s value AT THAT MOMENT -- design review D4 "late joiners
 * get the banner too": `RecordingStatusChanged` only fires on a CHANGE, so a participant joining a
 * room that is ALREADY recording would otherwise see neither the persistent badge nor the one-time
 * notice banner until some LATER stop/start transition, if one ever happens before they leave. This
 * class never reads [Room.isRecording] itself outside these two call sites -- `ConferenceScreen.kt`
 * owns all resulting UI state (badge visibility, banner, `document.title`), this class only relays
 * the raw signal.
 *
 * **Chat trust boundary** (see [ConferenceChatMessage] KDoc): a `DataReceived` payload's own
 * `senderMemberId`/`senderDisplayName` fields are attacker-controllable by any room participant. This
 * class OVERWRITES both with the SDK-supplied [RemoteParticipant.identity]/`.name` of the participant
 * argument the event itself carries (server-verified via the signed join token's `sub`/`name` claims)
 * before ever calling [onChat] -- callers never see the untrusted, self-reported values. Own,
 * locally-sent messages are never delivered back to the sender by LiveKit's data channel, so
 * `ConferenceScreen.kt` renders its own outgoing chat messages itself, immediately on [sendChat]
 * returning, rather than waiting for an echo through [onChat].
 *
 * **Vote-nudge trust boundary** (V1.9.24): a `lapis-vote-nudge` payload is peer-to-peer and
 * unauthenticated -- any participant can send any bytes. It is therefore NEVER decoded, parsed or even
 * read; the topic alone triggers [onVoteNudge], throttled to once per 2 s ([VoteNudgeThrottle]). The
 * only permitted reaction is an authorised server re-query, so a forged nudge costs at most one extra
 * rate-limited `getRoomVotingState` call. [sendVoteNudge] is the sender side.
 *
 * **Speaking-priority signal** (V1.0 Videokonferenzen Wave 4 "Politur", D3): [onActiveSpeakersChanged]
 * relays [RoomEvent.ActiveSpeakersChanged] verbatim as a list of identities -- this class does not
 * debounce or cache it. `ConferenceScreen.kt`'s own periodic sweep (not this class) is what turns raw,
 * sub-second speaking-level transitions into a calm, non-strobing grid reflow -- see that file's own
 * KDoc "D3" for why the debounce lives there, not here.
 *
 * **Reconnect signal** (V1.0 Videokonferenzen Wave 4 "Politur", D10): [onReconnecting]/[onReconnected]
 * relay [RoomEvent.Reconnecting]/[RoomEvent.Reconnected] verbatim -- both fire with zero JS arguments,
 * same "extra Kotlin lambda parameters bind to `undefined`" pattern already used for
 * [RoomEvent.Disconnected] below. `ConferenceScreen.kt`'s own named connection-state machine (not this
 * class) owns what a transition means for the UI -- this class only relays the raw LiveKit signal.
 *
 * **Local mute state is event-driven, never purely optimistic** (bug fix, GitHub issue #3 "Audio
 * Mute and Camera Toggle Controls Are Unreliable"). [onLocalTrackMuteChanged] relays
 * [RoomEvent.TrackMuted]/[RoomEvent.TrackUnmuted], filtered in [wireEvents] to events whose
 * `participant.identity` equals [Room.localParticipant]'s own -- LiveKit fires this event for BOTH
 * local and remote participants on the same room-wide listener, so this class, not
 * `ConferenceScreen.kt`, is the one place that already knows which `identity` is "me". Before this
 * fix, `ConferenceScreen.kt`'s `micEnabled`/`cameraEnabled` were written ONLY from the button
 * click handler's own optimistic "the call to [setMicrophone]/[setCamera] didn't throw" branch --
 * correct for a click-caused change, but silently stale for every OTHER cause LiveKit can mute/
 * unmute a local track on its own (a reconnect that re-publishes with a different enabled state, a
 * device error ending the track, a mid-call permission revocation). [onLocalTrackMuteChanged] is now
 * the single source of truth the button state derives from; the click handlers still flip
 * optimistically for instant feedback, but the very next event this class relays reconciles that
 * against LiveKit's own authoritative state regardless of what caused the change.
 *
 * **[setCamera]/[setMicrophone]/[setScreenShare] no longer silently do nothing on a null [room].**
 * The previous `room?.localParticipant?.setMicrophoneEnabled(enabled)?.await()` shape returned
 * `Unit` (a non-null success value) via the safe-call chain even when [room] was `null` and nothing
 * was ever asked of LiveKit -- the button click handler's `result != null` check then can't tell
 * "the toggle actually happened" from "there was no room to toggle anything on", and would flip the
 * UI to claim success for a call that silently did nothing. Each now requires a non-null [room]
 * explicitly. [setScreenShare] still throws [IllegalStateException] on a null [room], surfaced by
 * `guarded {}`'s catch-all as a real error toast instead of a false "on" -- correct for that method,
 * since its `guarded {}` call site still uses the OLD "non-null result == success" convention (see
 * that call site in `ConferenceScreen.kt`). [setCamera]/[setMicrophone] do NOT throw on a null
 * [room] any more (round-2 review fix, race condition) -- see their own KDoc for why: since the
 * round-1 review fix inverted their `guarded {}` call sites to the NEW "null == success" convention
 * (a `ConferenceDeviceFailure?` return value, not an exception, is now the failure signal), a
 * `throw` on a null [room] would collide with that convention -- `guarded {}` catches ANY
 * `Throwable` and returns `null` for it, indistinguishable from this method's own "null == success"
 * return. [room] can legitimately go `null` between a click starting the coroutine and this check
 * running (see [disconnect]), so this was a reachable false-success bug, not a theoretical one. Both
 * methods now return [ConferenceDeviceFailure.OTHER] directly for a null [room] instead.
 *
 * **Whiteboard trust boundary** (V1.0 Videokonferenzen Wave 7 "Whiteboard", see
 * [network.lapis.cloud.shared.rpc.IConferenceWhiteboardService] KDoc): [onWhiteboardPreview]/
 * [onWhiteboardCommit] mirror [onChat]'s own trust-boundary discipline -- the AUTHOR is always the
 * SDK-verified [RemoteParticipant.identity]/`.name` of the event's own participant argument, never
 * anything client-supplied. There is nothing to accidentally trust here anyway:
 * [WhiteboardStrokeWireDto] carries no author field at all (unlike [ConferenceChatMessage], which
 * has to overwrite self-reported fields), so this is a structural guarantee, not just a discipline.
 * [sendWhiteboardPreview]/[sendWhiteboardCommit] mirror [sendChat]'s shape exactly, differing only in
 * `reliable`/`topic` -- see [WHITEBOARD_PREVIEW_TOPIC]/[WHITEBOARD_COMMIT_TOPIC] KDoc for why the
 * preview channel is deliberately UNRELIABLE (`reliable = false`) while commit is RELIABLE, same as
 * chat.
 *
 * **Security-audit fix -- payload validation is NOT optional here, unlike chat.** Chat payloads are
 * bounded by nothing more than "whatever a text message needs" and get rendered as inert text. A
 * whiteboard stroke is different: `ConferenceWhiteboardController.drawStroke` replays `points` into
 * Canvas2D calls on every animation frame and assigns `color`/`strokeWidth` straight into
 * `ctx.strokeStyle`/`ctx.lineWidth`. Because this server never observes LiveKit data-channel traffic
 * at all (see [network.lapis.cloud.shared.rpc.IConferenceWhiteboardService] KDoc "double-write"), the
 * `commitStroke` RPC's own `validateStroke` (point-count cap, canvas-bounds check, width range, color
 * allowlist) NEVER runs against anything published on [WHITEBOARD_PREVIEW_TOPIC]/
 * [WHITEBOARD_COMMIT_TOPIC] -- any current room participant already holds a LiveKit token and can
 * publish an arbitrary payload on either topic directly, bypassing the UI entirely. This handler is
 * therefore the ONLY enforcement point for that path, and applies the SAME bounds via
 * [WhiteboardStrokeWireDto.isStructurallyValid] (shared with the server's `validateStroke`
 * specifically so the two can never drift apart) before ever calling [onWhiteboardPreview]/
 * [onWhiteboardCommit] -- an oversized/out-of-bounds stroke is silently dropped, exactly like a
 * malformed [ConferenceChatMessage] JSON payload already is via [runCatching] here.
 *
 * **Notes trust boundary** (V1.0 Videokonferenzen Wave 8 "Geteilte Notizen", see
 * [network.lapis.cloud.shared.rpc.IConferenceNotesService] KDoc). [onNotesCommit]'s AUTHOR
 * parameters are always the SDK-verified [RemoteParticipant.identity]/`.name`, never anything
 * client-supplied ([NoteBlockBroadcastDto] structurally carries no author field at all, same
 * guarantee as [WhiteboardStrokeWireDto]), and [NoteBlockBroadcastDto.isStructurallyValid] is still
 * mandatory before this even decodes/forwards a payload -- this server never observes data-channel
 * traffic, so an oversized/malformed packet must be dropped here, a decoding-safety concern.
 *
 * **Security-audit fix -- a forged packet is NOT harmless here, unlike the reasoning this KDoc
 * previously stated.** An earlier version of this KDoc argued a forged `lapis-notes-commit` packet
 * "grants an attacker nothing they could not already do for real via `commitBlockEdit`" -- that was
 * wrong. Nothing binds a broadcast's `content`/`version` to an actual server-CAS-accepted commit;
 * unlike a real `commitBlockEdit` call, a forged packet never touches `ConferenceNotesState` at all,
 * so it can DEFACE a block or inject a fake one in every other open panel while the true server state
 * (and `saveAsDocument`'s export of it) stays untouched, and it can POISON another participant's
 * locally-tracked base version into rejecting their own genuinely non-stale next save. See
 * `ConferenceNotesController`'s class KDoc "Required change #3" for the fix: this class still relays
 * every structurally-valid packet verbatim (unchanged below) -- the correction lives entirely on the
 * RECEIVING side, where `ConferenceNotesController.applyCommitBroadcast` now treats the packet purely
 * as a resync trigger and never writes its payload into local state directly.
 * [sendNotesCommit] mirrors [sendChat]/[sendWhiteboardCommit]'s shape.
 *
 * **Device selection during an active call** (V1.3.x Geräteauswahl, GitHub issue #2). [listDevices]/
 * [activeDeviceId]/[switchDevice] are the ONLY new surface this wave adds -- no pre-join device
 * picker exists (deliberately out of scope, same D2 deferral this class KDoc's own opening
 * paragraph already documents for camera/microphone permissions). [onActiveDeviceChanged]/
 * [onMediaDevicesChanged]/[onMediaDevicesError] relay LiveKit's own device-lifecycle events
 * verbatim, same "this class only relays the raw signal, `ConferenceScreen.kt` owns the UI"
 * discipline as [onReconnecting]/[onReconnected] above. See [classifyDeviceFailure] for the ONE
 * place a raw JS device error becomes a [ConferenceDeviceFailure].
 *
 * **Hintergrundeffekte** (V1.4.23): [onLocalCameraTrackPublished] relays ONLY the raw
 * `RoomEvent.LocalTrackPublished` signal for the own camera; `ConferenceScreen.kt`/
 * `ConferenceBackgroundController` own the application of the chosen effect. Verified against
 * `livekit-client` 2.21.0: a processor that is set SURVIVES `switchActiveDevice`/`restartTrack`/camera
 * off-on by itself (`setMediaStreamTrack` calls `processor.restart()`), so this event is an idempotent
 * belt-and-braces path, not the main mechanism. [setCamera]/[setMicrophone]/`switchDevice`/[disconnect]
 * are unchanged by that feature.
 */
class LiveKitRoomSession(
    private val onRemoteTrack: (identity: String, displayName: String, track: Track, publication: TrackPublication) -> Unit,
    private val onRemoteTrackGone: (identity: String, track: Track, publication: TrackPublication) -> Unit,
    private val onParticipantJoined: (identity: String, displayName: String) -> Unit,
    private val onParticipantLeft: (identity: String) -> Unit,
    private val onLocalVideoTrack: (Track?) -> Unit,
    private val onLocalTrackMuteChanged: (source: String, muted: Boolean) -> Unit,
    private val onRecordingStatusChanged: (isRecording: Boolean) -> Unit,
    private val onActiveSpeakersChanged: (identities: List<String>) -> Unit,
    /** V1.3.x Geräteauswahl -- relays [RoomEvent.ActiveDeviceChanged] verbatim, see that constant's
     * own KDoc: fires ONLY as a consequence of THIS client's own [switchDevice] call, never from a
     * raw hotplug alone. */
    private val onActiveDeviceChanged: (kind: ConferenceDeviceKind, deviceId: String) -> Unit,
    /** V1.3.x Geräteauswahl -- relays [RoomEvent.MediaDevicesChanged] verbatim: an OS-level hotplug,
     * carries no kind information, caller must re-enumerate all device kinds it cares about. */
    private val onMediaDevicesChanged: () -> Unit,
    /** V1.3.x Geräteauswahl -- relays [RoomEvent.MediaDevicesError], see that constant's own KDoc:
     * [kind] is `null` whenever the underlying event's own `kind` argument is `undefined` (any
     * source other than microphone/camera -- see `LiveKitJs.kt`'s own KDoc). Never fires for a
     * speaker/[ConferenceDeviceKind.SPEAKER] failure -- see [switchDevice] for that path instead. */
    private val onMediaDevicesError: (kind: ConferenceDeviceKind?, failure: ConferenceDeviceFailure) -> Unit,
    private val onChat: (ConferenceChatMessage) -> Unit,
    private val onWhiteboardPreview: (authorMemberId: String, authorDisplayName: String, stroke: WhiteboardStrokeWireDto) -> Unit,
    private val onWhiteboardCommit: (authorMemberId: String, authorDisplayName: String, stroke: WhiteboardStrokeWireDto) -> Unit,
    private val onNotesCommit: (authorMemberId: String, authorDisplayName: String, broadcast: NoteBlockBroadcastDto) -> Unit,
    private val onReconnecting: () -> Unit,
    private val onReconnected: () -> Unit,
    /** V1.9.69 -- receives WHY the room disconnected ([DisconnectCause]); never swallow it, see [disconnectCauseOf]. */
    private val onDisconnected: (DisconnectCause) -> Unit,
    /** Fired exactly once per [connect] call, immediately BEFORE the single relay-fallback retry
     * starts -- purely so `ConferenceScreen.kt` can swap its connection status line to accurate copy
     * for the second, up-to-15-second attempt. Never fired when the first attempt succeeds, and never
     * more than once (there is no third attempt). */
    private val onRelayFallback: () -> Unit = {},
    /** V1.4.23 Hintergrundeffekte -- relayt [RoomEvent.LocalTrackPublished], gefiltert auf die eigene
     * Kamera (`publication.source == "camera"`, `track.kind == "video"`). Bis hierher war dieses Event
     * NICHT verdrahtet (nur Reconnecting/Reconnected). Zweck ausschliesslich: den gewaehlten
     * Hintergrundeffekt auf den (re-)publizierten Track anwenden -- die Selbstansicht bleibt unangetastet,
     * dafuer ist [onLocalVideoTrack] weiterhin allein zustaendig, und es wird KEIN zweites `<video>` an
     * denselben Track gehaengt (Atkinson-Ruling K3). */
    private val onLocalCameraTrackPublished: (Track) -> Unit = {},
    /** V1.9.114 -- relays [RoomEvent.LocalTrackPublished] for the own MICROPHONE (no track handed on: the filter chain reads it from the room). Zweck
     * ausschliesslich: die gemerkte Rauschunterdrueckung auf den (re-)publizierten Mikrofon-Track anwenden (idempotent, wie bei der Kamera). */
    private val onLocalMicrophoneTrackPublished: () -> Unit = {},
    /** Test seam (audit finding "Testabdeckung" -- [attemptConnect] previously hard-constructed
     * `Room(options)`, leaving [connect]'s own retry/orphan-guard/race-window orchestration
     * unreachable from a `jsTest` without a real browser/WebRTC stack). Defaults to the real
     * constructor; `jsTest` call sites inject a fake `Room`-shaped object instead (duck-typed --
     * `Room` is an `external class`, so any JS object exposing the same method/property names
     * works identically to the real thing at the call sites this class uses). */
    private val roomFactory: (RoomOptions) -> Room = { options -> Room(options) },
    /** V1.9.120 -- a person (not the local one, not a recorder) joined / left: the counts include the local participant. NOT fired for the
     * first roster ([seedRoster]) or a resync ([resyncRoster]); [PresenceEvent.armed] / [PresenceEvent.reconnectingLocally] tell the consumer
     * whether a tone may sound. Never throws into the SDK (a consumer exception is swallowed). */
    private val onPresenceJoin: (PresenceEvent) -> Unit = {},
    private val onPresenceLeave: (PresenceEvent) -> Unit = {},
    /** Test seam of the clock behind the reconnect grace window (milliseconds, monotonic). */
    presenceClock: () -> Double = { window.performance.now() },
    /**
     * V1.9.24 -- fires at most once per 2 s after a peer's vote nudge. Carries NO data: the nudge payload
     * is peer-to-peer, unauthenticated and DISCARDED; the only allowed reaction is a server re-query
     * (`getRoomVotingState`). See class KDoc "Vote-nudge trust boundary".
     */
    private val onVoteNudge: () -> Unit = {},
    /** Test seam: lets a `jsTest` inject a deterministic [VoteNudgeThrottle] (fake clock/scheduler). */
    voteNudgeThrottleFactory: ((onRefresh: () -> Unit) -> VoteNudgeThrottle)? = null,
    /**
     * V1.9.62 Begegnungsraum (B2) -- the second, runtime lock of the listen-only rule (the first is the compile-time split of
     * `EncounterMediaSession.kt`, the third is the LiveKit token grant `canPublish = false` the server mints). `false` makes
     * [setCamera], [setMicrophone] and [setScreenShare] return at once WITHOUT touching the SDK -- so no `getUserMedia`, no permission
     * prompt, no published track, whatever a caller does. The device listing and switching are empty/refused too, because enumerating
     * devices is what some browsers answer with a permission heuristic. The conference passes nothing and keeps `true`.
     */
    private val publishEnabled: Boolean = true,
    /**
     * V1.9.62 -- a decoded [EncounterReaction] and its SENDER. The sender is ONLY ever the SDK-verified `participant.identity` of the
     * data packet, never a field of the payload (which is not even read for one): see [EncounterReactionWire]. Never fires for a
     * payload that is too long, malformed or of an unknown shape.
     */
    private val onEncounterReaction: (senderIdentity: String, reaction: EncounterReaction) -> Unit = { _, _ -> },
    /** V1.9.62 -- the browser's audio autoplay permission changed (`false` = blocked, show "Ton einschalten"); also seeded once after connect. */
    private val onAudioPlaybackChanged: (canPlay: Boolean) -> Unit = {},
    /**
     * V1.9.79 -- somebody announced "the seats changed, reload the list". The sender is ONLY the SDK-verified `participant.identity`; the
     * payload is NEVER decoded (like the vote nudge): a packet over [ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES] is dropped, everything else
     * only asks the caller to re-query the server, which stays the authority on who sits where.
     */
    private val onEncounterSeatNudge: (senderIdentity: String) -> Unit = {},
    /**
     * V1.9.95 -- the pulpit's blessing arrived. Carries NO data: the packet is accepted only when it has NO participant (it comes from
     * the server's SendData, which stamps no sender) and a length of at most [ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES]; the payload is
     * never decoded. Known gap: the SDK also reports `undefined` for a sender it does not know yet (join race / full reconnect), see
     * `docs/architecture/encounter-space.adoc` "Blessing".
     */
    private val onEncounterBlessing: () -> Unit = {},
    /**
     * V1.9.96 -- the pulpit's bell arrived. Same rule as the blessing: carries NO data, accepted only WITHOUT a participant and with a
     * length of at most [ENCOUNTER_BELL_MAX_PAYLOAD_BYTES]; the payload is never decoded.
     */
    private val onEncounterBell: () -> Unit = {},
    /**
     * V1.9.138 -- the server's temporary-floor signal ([EncounterFloorSignal]); see [encounterFloorPacket] for the strict acceptance rule
     * (never from a participant, 1..[ENCOUNTER_FLOOR_MAX_PAYLOAD_BYTES] bytes, validated shape). It grants nothing by itself: without the
     * server's `UpdateParticipant` LiveKit refuses the publish anyway.
     */
    private val onEncounterFloor: (EncounterFloorSignal) -> Unit = {},
    /**
     * V1.9.166 -- the grid map packets ([EncounterMapPacket]). Same rule as the floor and for a stronger reason: members may publish data
     * (reactions), so a peer could forge a position. Only the server's `SendData` is accepted (a packet that carries a sending participant is
     * dropped), 1..[ENCOUNTER_MAP_MAX_PAYLOAD_BYTES] bytes, strictly validated by [encounterMapPacket]. The branch sits BEFORE the participant check.
     */
    private val onEncounterMap: (EncounterMapPacket) -> Unit = {},
    /**
     * V1.9.362 -- the proximity-audio state packet ([EncounterProximityStateDto], "Hoeren in der Naehe" on/off plus an opaque epoch). Server only
     * (a packet that carries a sending participant is dropped), 1..[ENCOUNTER_PROXIMITY_MAX_PAYLOAD_BYTES] bytes, strictly validated by
     * [encounterProximityPacket]. The branch sits BEFORE the participant check. It carries no person and no position.
     */
    private val onEncounterProximity: (EncounterProximityStateDto) -> Unit = {},
    /**
     * V1.9.143 -- the server's recording signal ([EncounterRecordingSignal]): "the pulpit is being recorded" and, point to point, "the pulpit is asked
     * to agree". Same rule as the floor: never from a participant (a forged "recording off" would hide a running recording), 1..[ENCOUNTER_RECORDING_MAX_PAYLOAD_BYTES]
     * bytes, strictly validated by [encounterRecordingPacket]. The branch sits BEFORE the participant check.
     */
    private val onEncounterRecording: (EncounterRecordingSignal) -> Unit = {},
    /**
     * V1.9.156 -- the state of an EVENT room: is it being recorded / streamed ([EventCaptureLiveDto]). Same rule as the pulpit recording signal and for
     * the same reason, stricter than usual because a guest without an account may publish data: only the server's `SendData` is accepted (a packet that
     * carries a sending participant is a forged "nothing is recorded"), 1..[EVENT_CAPTURE_MAX_PAYLOAD_BYTES] bytes, strictly validated by [eventCapturePacket].
     * The branch sits BEFORE the participant check.
     */
    private val onEventCapture: (EventCaptureLiveDto) -> Unit = {},
    /**
     * V1.9.280 -- the server asks THIS person to acknowledge the capture consent (a release was switched on after they entered). Same rule as the banner
     * (only a packet WITHOUT a sending participant, 1..[EVENT_CAPTURE_ASK_MAX_PAYLOAD_BYTES] bytes, strictly validated by [eventCaptureAskPacket]); a
     * forged ask would only open a dialog the person can answer, but a guest may publish data, so it is dropped like every other server packet.
     */
    private val onEventCaptureAsk: () -> Unit = {},
    /**
     * V1.9.280 -- "N of M acknowledged", sent point to point to the MODERATORS only; same acceptance rule ([eventCaptureCountPacket]). It informs the UI
     * only and names nobody.
     */
    private val onEventCaptureCount: (EventCaptureConsentCountDto) -> Unit = {},
    /**
     * V1.9.108 -- the mute state of ANOTHER participant's track changed (`RoomEvent.TrackMuted`/`TrackUnmuted` for a remote participant;
     * until now only the local ones were relayed). [source] is the publication source (`"microphone"`, ...). Replaces the "does a
     * subscribed track exist" approximation `ConferenceScreen.kt` used for the roster's microphone state. The initial state of a track
     * comes from `TrackPublication.isMuted` at subscription.
     */
    private val onRemoteTrackMuteChanged: (identity: String, source: String, muted: Boolean) -> Unit = { _, _, _ -> },
    /**
     * V1.9.108 -- a moderation signal of the SERVER ([ConferenceModerationSignal]); see [conferenceModerationPacket] for the strict
     * acceptance rule (never from a participant). It informs the UI only.
     */
    private val onModerationSignal: (ConferenceModerationSignal) -> Unit = {},
    /**
     * V1.9.108 -- whether the OWN permission lets this person publish a microphone ([microphoneAllowedByPermission]); fired once after
     * connect and on every `ParticipantPermissionsChanged` of the local participant. The truth for the microphone button of a locked room.
     */
    private val onLocalMicrophonePermission: (allowed: Boolean) -> Unit = {},
    /**
     * V1.9.282 -- whether the OWN permission lets this person publish a screen share ([screenShareAllowedByPermission]; an empty source list
     * counts as NOT allowed here, the button is fail-closed); fired once after connect and on every `ParticipantPermissionsChanged` of the
     * local participant. Used by the call view of an event guest, who may share only while a moderator allows it.
     */
    private val onLocalScreenSharePermission: (allowed: Boolean) -> Unit = {},
    /** V1.9.282 -- the own screen share track was unpublished (the browser's "stop sharing", a withdrawn permission, or [setScreenShare] `false`). */
    private val onLocalScreenShareEnded: () -> Unit = {},
    /**
     * V1.9.127 -- the server-ordered raised-hand queue ([ConferenceHandQueueDto]); see [conferenceHandsPacket] for the strict acceptance rule
     * (never from a participant, validated shape, at most [CONFERENCE_HANDS_MAX_PAYLOAD_BYTES] bytes). The caller still drops an older `seq`.
     */
    private val onHandQueue: (ConferenceHandQueueDto) -> Unit = {},
    /**
     * V1.9.133 -- the display-only conference timer ([ConferenceTimerDto]); see [conferenceTimerPacket] for the strict acceptance rule (never
     * from a participant, validated shape, at most [CONFERENCE_TIMER_MAX_PAYLOAD_BYTES] bytes). The caller still drops an older `seq`.
     */
    private val onTimer: (ConferenceTimerDto) -> Unit = {},
    /**
     * V1.9.127 -- a reaction of another participant. The sender is ONLY the SDK-verified `participant.identity` of the packet, never a
     * field of the payload (see [ConferenceReactionWire]); `decode` never throws and drops everything that is not one of the eight reactions.
     */
    private val onConferenceReaction: (senderIdentity: String, reaction: ConferenceReaction) -> Unit = { _, _ -> },
    /**
     * V1.9.304 -- the SERVER's "a room poll started or ended" packet. Carries NO data: the packet is accepted ONLY when it comes from the server
     * (no sending participant), its payload is NEVER read, and the only permitted reaction is a re-query of `getRoomPollState`. Throttled like
     * [onVoteNudge]. A forged peer packet is dropped by [roomPollNudgeAccepted].
     */
    private val onRoomPollNudge: () -> Unit = {},
    /** Test seam: lets a `jsTest` inject a deterministic [VoteNudgeThrottle] for the room-poll nudge. */
    roomPollNudgeThrottleFactory: ((onRefresh: () -> Unit) -> VoteNudgeThrottle)? = null,
) {
    private var room: Room? = null

    /** V1.9.120 -- when a join/leave tone may sound at all: armed after the first roster, silent while this client reconnects. */
    private val presence = PresenceTracker(presenceClock)

    private val voteNudgeThrottle: VoteNudgeThrottle =
        (voteNudgeThrottleFactory ?: { onRefresh -> VoteNudgeThrottle(onRefresh = onRefresh) })(onVoteNudge)

    private val roomPollNudgeThrottle: VoteNudgeThrottle =
        (roomPollNudgeThrottleFactory ?: { onRefresh -> VoteNudgeThrottle(onRefresh = onRefresh) })(onRoomPollNudge)

    /**
     * True only for the (normally brief) window inside [connect]'s relay-fallback retry where
     * [room] is intentionally `null` -- see [connect] KDoc "Orphaned first Room" -- while a
     * connection attempt is still logically in progress: the failed first [Room] is being torn
     * down, or the second (`iceTransportPolicy = "relay"`) attempt is already under way. [disconnect]
     * consults this to tell that window apart from every OTHER reason [room] can be `null` (never
     * connected yet, or already cleanly disconnected), for which it must remain the pre-existing
     * silent no-op -- audit finding "Race (disconnect() silent no-op during relay-retry teardown)".
     */
    private var connectInFlight = false

    /** Set by [disconnect] when it runs while [connectInFlight] is true -- there is no live [Room]
     * for it to act on at that instant. [connect] checks this immediately after the relay retry
     * resolves and, if set, tears down whatever [Room] the retry just established (if any) instead
     * of silently leaving a call running that the user (or the server, via a `beforeunload`/
     * `pagehide` teardown) already asked to leave. */
    private var disconnectRequestedWhileConnecting = false

    /**
     * @param turnServers audit-round-1 fix -- fresh, short-lived TURN relay credentials from
     *   `ConferenceJoinTokenDto.turnServers` (see that field's own KDoc), passed straight through as
     *   `RoomOptions.rtcConfig.iceServers`, a real WebRTC `RTCConfiguration` field `livekit-client`
     *   forwards to the underlying `RTCPeerConnection` unchanged. Empty (the default) iff the server
     *   has no TURN configured -- `rtcConfig` is then left `null` entirely, matching this method's
     *   pre-fix behaviour exactly (no ICE servers beyond whatever LiveKit itself provides).
     * @return `null` on success, a [ConferenceConnectFailure] describing why the connection could not
     *   be established -- this method deliberately NEVER throws (a `CancellationException` is the ONE
     *   exception re-thrown, so coroutine cancellation still works): every internal failure, INCLUDING
     *   one that escapes the relay-fallback retry below, collapses into this return value instead. This
     *   is the same "`null` means success" convention [setCamera]/[setMicrophone] already established
     *   -- see class KDoc "[setCamera]/[setMicrophone]/[setScreenShare] no longer silently do nothing
     *   on a null [room]" for why colliding this with `guarded {}`'s own `null`-on-any-`Throwable`
     *   catch-all would be a reachable false-success bug, not a theoretical one.
     *
     * **Relay fallback** (bug report from an ELB board member, 2026-09-10: "in some browsers audio and
     * video do not start at all"): `room.connect()` internally waits up to `peerConnectionTimeout`
     * (`livekit-client` 2.21.0 default: 15 000 ms) for the WebRTC `PeerConnection` to establish, and
     * REJECTS with a `ConnectionError` carrying a numeric `.reason` if it never does (verified against
     * the compiled `livekit-client.esm.mjs`'s `waitForPCInitialConnection`/`ensurePCTransportConnection`
     * chain) -- see [ConnectionErrorReason]/[conferenceShouldRetryOverRelay] KDoc for exactly which
     * reasons this method retries. On a retryable failure, this method attempts EXACTLY ONE further
     * `connect()`, this time with `RTCConfiguration.iceTransportPolicy = "relay"` (see `LiveKitJs.kt`'s
     * own KDoc on that field), forcing every media packet through a TURN relay -- a browser whose
     * privacy settings (Brave Shields) or network blocks the direct ICE path but permits a relay can
     * often connect this way even when the unconstrained first attempt cannot. There is no third
     * attempt and no loop: a `while`/recursive retry here would risk an unbounded wait and, worse, a
     * client-side amplification effect against this server's own signalling endpoint.
     *
     * **The retry does NOT re-mint a join token or call any RPC again** (T13 in this wave's plan) --
     * it reuses the exact same [token]/[turnServers] the caller already holds. A second `joinRoom`/
     * `requestBreakoutJoinToken` call here would create a second `conference_participation` row and
     * re-run the non-member-participant-cap gate for no reason; the retry is purely a client-side
     * WebRTC transport change, nothing server-visible changes between the two attempts.
     *
     * **Orphaned first `Room` on retry** -- see [onOwned] KDoc for why every listener registered
     * through [wireEvents] must go through that guard rather than a bare [Room.on]: without it, a late
     * `RoomEvent.Disconnected` from the abandoned first-attempt `Room` (whose `disconnect()` call below
     * is fire-and-forget, its own network teardown can still take a moment) would eject the participant
     * from the relay attempt that is still in progress.
     */
    suspend fun connect(
        serverUrl: String,
        token: String,
        turnServers: List<ConferenceTurnServer> = emptyList(),
    ): ConferenceConnectFailure? {
        connectInFlight = true
        try {
            return when (val firstAttempt = attemptConnect(serverUrl, token, turnServers, forceRelay = false)) {
                is ConnectAttemptResult.Success -> null
                is ConnectAttemptResult.Failed -> {
                    val firstReason = firstAttempt.reason
                    if (!conferenceShouldRetryOverRelay(firstReason)) {
                        ConferenceConnectFailure.OTHER
                    } else {
                        // SECURITY: only the numeric reason and a static string ever reach this log
                        // line -- NEVER turnServers (carries username/credential), NEVER token,
                        // NEVER serverUrl with its query, NEVER a raw exception message (may embed
                        // SDK/browser-internal URLs).
                        kotlin.js.console.warn(
                            "LiveKit connect failed (reason=$firstReason); retrying once with " +
                                "iceTransportPolicy=relay -- see LiveKitRoomSession.connect KDoc",
                        )
                        onRelayFallback()
                        // Orphan guard: from this line on, every listener the failed first Room
                        // registered through wireEvents/onOwned becomes a no-op -- see connect KDoc
                        // "Orphaned first Room". [room] is `null` from here until the next
                        // attemptConnect call sets it -- see [connectInFlight] KDoc for why
                        // [disconnect] must not treat that window as "nothing to do".
                        val failedRoom = room
                        room = null
                        if (failedRoom != null) {
                            runCatching { failedRoom.disconnect(true).await() }
                        }
                        val relayAttempt = attemptConnect(serverUrl, token, turnServers, forceRelay = true)
                        val leaveRequestedDuringRetry = disconnectRequestedWhileConnecting
                        disconnectRequestedWhileConnecting = false
                        if (leaveRequestedDuringRetry) {
                            // [disconnect] ran while [room] was transiently `null` above and could not
                            // act on anything then -- tear down whatever the relay attempt just
                            // established (if it succeeded) instead of leaving a live call running
                            // that the user/server already ended.
                            val connectedRoom = room
                            room = null
                            if (connectedRoom != null) {
                                runCatching { connectedRoom.disconnect(true).await() }
                            }
                            ConferenceConnectFailure.OTHER
                        } else {
                            when (relayAttempt) {
                                is ConnectAttemptResult.Success -> null
                                is ConnectAttemptResult.Failed -> {
                                    val relayReason = relayAttempt.reason
                                    // Same "the caller/server already ended this attempt, that is not
                                    // a relay failure" distinction the FIRST attempt already makes via
                                    // conferenceShouldRetryOverRelay above (ConnectionErrorReason
                                    // Cancelled=3 / LeaveRequest=4) -- audit finding "relay result
                                    // pauschal auf RELAY_EXHAUSTED ohne erneute Reason-Prüfung". A
                                    // participant who hits "Verlassen" (not gated on connection state)
                                    // or a server-side LeaveRequest DURING the up-to-15s relay retry
                                    // must see the ordinary "you left" outcome, never the alarming
                                    // "could not connect even via relay" toast.
                                    if (relayReason == 3 || relayReason == 4) {
                                        ConferenceConnectFailure.OTHER
                                    } else {
                                        ConferenceConnectFailure.RELAY_EXHAUSTED
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            return ConferenceConnectFailure.OTHER
        } finally {
            connectInFlight = false
        }
    }

    /**
     * One connection attempt -- builds a fresh [Room] (via [roomFactory]), wires its events, and
     * awaits `room.connect(...)`. Returns [ConnectAttemptResult.Success] on success (leaving [room]
     * pointing at the now-connected [Room], and performing the same "late-joiner seed"
     * [onRecordingStatusChanged]/[seedRoster] calls the pre-fix [connect] always made), or
     * [ConnectAttemptResult.Failed] carrying the failed attempt's [ConnectionErrorReason] (`null` if
     * unreadable) on failure -- see [ConnectAttemptResult]'s own KDoc for why this is a dedicated
     * type rather than a plain `Int?`. NEVER throws itself except for
     * [kotlinx.coroutines.CancellationException], which propagates verbatim so coroutine cancellation
     * still works.
     *
     * [forceRelay] set `RTCConfiguration.iceTransportPolicy = "relay"` with NO `iceServers` entry
     * whenever [turnServers] is empty -- `livekit-client`'s own `makeRTCConfiguration` only ever fills
     * `iceServers` from the server's `clientConfiguration` when the caller-supplied `rtcConfig` does
     * NOT already set it (verified against the compiled bundle), so the relay fallback still works even
     * for a deployment that has not configured this codebase's own TURN minting -- it falls back to
     * whatever ICE servers LiveKit's own server-side `clientConfiguration` provides.
     */
    private suspend fun attemptConnect(
        serverUrl: String,
        token: String,
        turnServers: List<ConferenceTurnServer>,
        forceRelay: Boolean,
    ): ConnectAttemptResult {
        val options =
            obj<RoomOptions> {
                // Disabled (2026-09-12, live bug report): `adaptiveStream` pauses/resizes a
                // subscribed video track's rendering based on its <video> element's visibility/size
                // via the browser's own ResizeObserver/IntersectionObserver -- a well-known source of
                // "video goes black until the track is re-attached" independent of any app-level DOM
                // change, because it reacts to ANY geometry/visibility perturbation of the element,
                // not just ones the app itself caused. Reported live by a board member: the picture
                // goes black both when opening the "..." more-sheet (a `position: fixed` overlay that
                // renders on top of the video area, briefly perturbing its effective visibility to the
                // browser's observers) and when starting a recording (`updateStatusBadgesAndTitle`
                // shows/hides `statusBadgesPanel`, a sibling ABOVE `videoArea` in DOM order, which
                // genuinely reflows/repositions the video area beneath it) -- two otherwise unrelated
                // UI actions whose only common thread is a visibility/geometry change near the video
                // tiles, exactly what `adaptiveStream` watches for. Toggling the camera off/on "fixes"
                // it only because that forces a fresh `onLocalVideoTrack`/`track.attach()`, not because
                // it addresses a DOM bug -- an extensive investigation of `ConferenceScreen.kt`'s
                // deliberately raw-DOM video-tile handling found no `removeAll()`/re-render touching
                // `gridElement`'s subtree for either trigger, which is otherwise the leading cause of
                // exactly this symptom class in this codebase. `dynacast` (a sender-side "don't encode
                // unwatched simulcast layers" bandwidth optimization, unrelated to receiver-side
                // rendering) stays on -- no evidence ties it to this symptom, and there is no user
                // report of anything going wrong on the SENDING side. This is a best-effort mitigation
                // for a hard-to-reproduce-outside-a-live-call issue, not a confirmed root-cause fix --
                // re-open if the black-frame symptom persists after this change ships.
                //
                // V1.4.19 update: the real root cause of the "picture freezes after clicking 'Mehr'"
                // symptom was DOM re-parenting, not `adaptiveStream` -- a KVision re-render replaced
                // the raw-DOM grid/stage container, and the browser pauses a `<video>` that stays
                // outside the document longer than one task. Fixed in `ConferenceScreen.kt`
                // (`conferenceAdoptChildren` in the grid/stage insert hooks + the
                // `resumeStalledVideos` watchdog); `adaptiveStream = false` remains a mitigation only.
                adaptiveStream = false
                dynacast = true
                if (turnServers.isNotEmpty() || forceRelay) {
                    rtcConfig =
                        obj<RTCConfiguration> {
                            if (turnServers.isNotEmpty()) {
                                iceServers =
                                    turnServers
                                        .map { server ->
                                            obj<RTCIceServer> {
                                                urls = server.urls.toTypedArray()
                                                username = server.username
                                                credential = server.credential
                                            }
                                        }.toTypedArray()
                            }
                            if (forceRelay) {
                                iceTransportPolicy = "relay"
                            }
                        }
                }
            }
        presence.disarm()
        val newRoom = roomFactory(options)
        wireEvents(newRoom)
        room = newRoom
        return try {
            newRoom.connect(serverUrl, token).await()
            // Security-audit fix (MINOR, "attemptConnect klassifiziert Fehler der Nach-Erfolgs-Arbeit
            // als Verbindungsfehler und verwirft eine bereits erfolgreiche Verbindung") -- the
            // late-joiner seed (see class KDoc "Recording signal") now runs in its OWN try/catch,
            // separate from the one below that classifies `newRoom.connect(...)`'s own rejection.
            // Before this fix, both calls sat inside that same try: any exception either one threw
            // (e.g. `seedRoster`'s `room.remoteParticipants.forEach` on an unexpected shape, or an
            // `onParticipantJoined`/`onRecordingStatusChanged` consumer callback throwing) was
            // indistinguishable from a genuine `connect()` rejection, fell into
            // `connectionErrorReasonOf` (which cannot read a `.reason` off a non-`ConnectionError`,
            // so always `null`), and `conferenceShouldRetryOverRelay(null)` is deliberately `true` --
            // see that function's own KDoc "a missed retry costs a still-broken call". The result was
            // an ALREADY-CONNECTED session torn down (`connect()`'s `failedRoom.disconnect(true)`) and
            // a full, up-to-15s forced-relay retry triggered for a call that never actually failed to
            // connect. A failure here must never retroactively turn a resolved `connect()` into
            // `ConnectAttemptResult.Failed` -- the connection is real either way, so a seeding failure
            // is logged and swallowed (never rethrown, `CancellationException` aside so coroutine
            // cancellation still works) rather than reported as a connect failure the caller has no
            // correct action for.
            try {
                onRecordingStatusChanged(newRoom.isRecording)
                seedRoster(newRoom)
                // the first roster is in: from here on a join or a leave is a real event
                presence.arm()
                onAudioPlaybackChanged(newRoom.canPlaybackAudio)
                onLocalMicrophonePermission(localMicrophoneAllowed(newRoom))
                onLocalScreenSharePermission(localScreenShareAllowed(newRoom))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                // SECURITY: same discipline as the warning in [connect] above -- never log more than
                // a static string here, the connection is live and stays live regardless.
                kotlin.js.console.warn(
                    "LiveKit post-connect seeding failed; connection stays up -- see attemptConnect KDoc",
                )
            }
            ConnectAttemptResult.Success
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            ConnectAttemptResult.Failed(connectionErrorReasonOf(e.asDynamic()))
        }
    }

    /**
     * Registers [handler] for [event] on [this] ONLY for as long as this very [Room] instance is still
     * the session's [room]. Introduced with the relay-fallback retry (see [connect] KDoc "Orphaned
     * first Room"): a failed first `connect()` leaves an ORPHANED [Room] whose listeners are
     * unreachable for [Room.off] (no retained references, all registered as inline lambdas), and whose
     * late `RoomEvent.Disconnected` would otherwise drive `ConferenceScreen.kt`'s D10 connection-state
     * machine into `Resolving` and eject the participant from a relay attempt that is still in
     * progress. The identity check (`!==`, not `!=` -- these are `external interface`/`external class`
     * instances with no meaningful structural equality) makes every orphaned listener a no-op instead
     * of a functional no-op AND avoids ever disabling a listener on the CURRENTLY active [room].
     */
    private fun Room.onOwned(
        event: String,
        handler: (dynamic, dynamic, dynamic, dynamic) -> Unit,
    ) {
        val self = this
        on(event) { p0, p1, p2, p3 ->
            if (self !== this@LiveKitRoomSession.room) return@on
            handler(p0, p1, p2, p3)
        }
    }

    private fun wireEvents(room: Room) {
        room.onOwned(RoomEvent.ParticipantConnected) { p0, _, _, _ ->
            val participant = p0.unsafeCast<RemoteParticipant>()
            onParticipantJoined(participant.identity, participant.name ?: participant.identity)
            reportPresence(room, participant, joined = true)
        }
        room.onOwned(RoomEvent.ParticipantDisconnected) { p0, _, _, _ ->
            val participant = p0.unsafeCast<RemoteParticipant>()
            onParticipantLeft(participant.identity)
            reportPresence(room, participant, joined = false)
        }
        room.onOwned(RoomEvent.TrackSubscribed) { p0, p1, p2, _ ->
            val track = p0.unsafeCast<Track>()
            val publication = p1.unsafeCast<TrackPublication>()
            val participant = p2.unsafeCast<RemoteParticipant>()
            onRemoteTrack(participant.identity, participant.name ?: participant.identity, track, publication)
        }
        room.onOwned(RoomEvent.TrackUnsubscribed) { p0, p1, p2, _ ->
            val track = p0.unsafeCast<Track>()
            val publication = p1.unsafeCast<TrackPublication>()
            val participant = p2.unsafeCast<RemoteParticipant>()
            onRemoteTrackGone(participant.identity, track, publication)
        }
        room.onOwned(RoomEvent.TrackMuted) { p0, p1, _, _ ->
            val publication = p0.unsafeCast<TrackPublication>()
            // p1's static shape doesn't matter -- LocalParticipant/RemoteParticipant both carry
            // `identity` at runtime, see this class's own KDoc "Local mute state is event-driven".
            val identity = p1.unsafeCast<RemoteParticipant>().identity
            if (identity == room.localParticipant.identity) {
                onLocalTrackMuteChanged(publication.source, true)
            } else {
                onRemoteTrackMuteChanged(identity, publication.source, true)
            }
        }
        room.onOwned(RoomEvent.TrackUnmuted) { p0, p1, _, _ ->
            val publication = p0.unsafeCast<TrackPublication>()
            val identity = p1.unsafeCast<RemoteParticipant>().identity
            if (identity == room.localParticipant.identity) {
                onLocalTrackMuteChanged(publication.source, false)
            } else {
                onRemoteTrackMuteChanged(identity, publication.source, false)
            }
        }
        // V1.9.108 -- the server changed a permission (room lock). Only the LOCAL participant's own permission matters to this client;
        // it is re-read from the SDK rather than trusted from the event arguments.
        room.onOwned(RoomEvent.ParticipantPermissionsChanged) { _, p1, _, _ ->
            val identity = p1.unsafeCast<RemoteParticipant>().identity
            if (identity == room.localParticipant.identity) {
                onLocalMicrophonePermission(localMicrophoneAllowed(room))
                onLocalScreenSharePermission(localScreenShareAllowed(room))
            }
        }
        room.onOwned(RoomEvent.LocalTrackUnpublished) { p0, _, _, _ ->
            if (p0.unsafeCast<TrackPublication>().source == "screen_share") onLocalScreenShareEnded()
        }
        room.onOwned(RoomEvent.LocalTrackPublished) { p0, _, _, _ ->
            val publication = p0.unsafeCast<TrackPublication>()
            if (publication.source == "microphone") {
                onLocalMicrophoneTrackPublished()
                return@onOwned
            }
            if (publication.source != "camera") return@onOwned
            val rawTrack = publication.track ?: return@onOwned
            val track = rawTrack.unsafeCast<Track>()
            if (track.kind != "video") return@onOwned
            onLocalCameraTrackPublished(track)
        }
        // V1.9.120: a disconnect disarms the presence tones; the cause is still handed on in the same expression (ClientConferenceRejoinTripwireTest)
        room.onOwned(RoomEvent.Disconnected) { p0, _, _, _ -> onDisconnected(disconnectCauseOf(p0).also { presence.disarm() }) }
        room.onOwned(RoomEvent.Reconnecting) { _, _, _, _ ->
            presence.onReconnecting()
            onReconnecting()
        }
        room.onOwned(RoomEvent.Reconnected) { _, _, _, _ ->
            presence.onReconnected()
            onReconnected()
        }
        room.onOwned(RoomEvent.RecordingStatusChanged) { p0, _, _, _ ->
            // p0 is a raw JS boolean primitive here (LiveKit calls the listener with exactly one
            // argument), not one of this file's own `external interface` types -- see
            // `LiveKitJs.kt` file KDoc "Values returned from a Promise<dynamic>..." for why
            // `unsafeCast` (not `as`/`as?`) is this codebase's uniform cast discipline regardless.
            onRecordingStatusChanged(p0.unsafeCast<Boolean>())
        }
        room.onOwned(RoomEvent.ActiveSpeakersChanged) { p0, _, _, _ ->
            // p0 is a raw JS array here (LiveKit calls the listener with exactly one argument, an
            // Array<Participant>) -- unsafeCast to Array<dynamic> first (no RTTI for the element
            // type either), then unsafeCast each element to this file's own ActiveSpeaker shape,
            // same two-step discipline `LiveKitJs.kt`'s file KDoc documents for every other
            // `external interface` value pulled out of a `dynamic` here.
            val speakers = p0.unsafeCast<Array<dynamic>>()
            onActiveSpeakersChanged(speakers.map { it.unsafeCast<ActiveSpeaker>().identity })
        }
        // V1.3.x Geräteauswahl -- fires `(kind: string, deviceId: string)`, see RoomEvent.ActiveDeviceChanged KDoc.
        // An unrecognized `kind` string (should not happen -- only the three literals this file's own
        // switchActiveDevice call sites ever pass can come back here) is silently ignored rather than
        // crashing, same "unlisted event shape never throws" discipline as conferenceConnectionReduce.
        room.onOwned(RoomEvent.ActiveDeviceChanged) { p0, p1, _, _ ->
            val kind = ConferenceDeviceKind.entries.firstOrNull { it.jsKind == p0.unsafeCast<String>() } ?: return@onOwned
            onActiveDeviceChanged(kind, p1.unsafeCast<String>())
        }
        // V1.3.x Geräteauswahl -- fires with zero JS arguments, see RoomEvent.MediaDevicesChanged KDoc.
        room.onOwned(RoomEvent.MediaDevicesChanged) { _, _, _, _ -> onMediaDevicesChanged() }
        // V1.3.x Geräteauswahl -- fires `(error, kind: string | undefined)`, see RoomEvent.MediaDevicesError
        // KDoc. `kind` is `undefined` (Kotlin `null`) for any source that isn't microphone/camera.
        room.onOwned(RoomEvent.MediaDevicesError) { p0, p1, _, _ ->
            // p1 is `undefined` (unsafeCast to nullable, same "undefined-as-null" idiom as the
            // DataReceived handler's own `p0.unsafeCast<Uint8Array?>()` below) for any source other
            // than microphone/camera -- see RoomEvent.MediaDevicesError KDoc.
            val rawKind = p1.unsafeCast<String?>()
            val kind = rawKind?.let { s -> ConferenceDeviceKind.entries.firstOrNull { it.jsKind == s } }
            onMediaDevicesError(kind, classifyDeviceFailure(p0))
        }
        // V1.9.62 -- fires `(canPlayback: boolean)`; only the single boolean is read.
        room.onOwned(RoomEvent.AudioPlaybackStatusChanged) { p0, _, _, _ -> onAudioPlaybackChanged(p0.unsafeCast<Boolean>()) }
        room.onOwned(RoomEvent.DataReceived) { p0, p1, _, p3 ->
            val payload = p0.unsafeCast<org.khronos.webgl.Uint8Array?>() ?: return@onOwned
            // V1.9.95 -- the blessing is accepted ONLY from the server (a packet WITHOUT a participant); the payload is never decoded,
            // only its length is looked at. This branch must stay BEFORE the participant check below, which drops participant-less packets.
            if (p3 == ENCOUNTER_BLESSING_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                val accepted = encounterBlessingPacketAccepted(fromParticipant = fromParticipant, payloadLength = payload.length)
                if (accepted) onEncounterBlessing()
                return@onOwned
            }
            // V1.9.96 -- the bell: the same rule, a branch of its own, also BEFORE the participant check.
            if (p3 == ENCOUNTER_BELL_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                val accepted = encounterBellPacketAccepted(fromParticipant = fromParticipant, payloadLength = payload.length)
                if (accepted) onEncounterBell()
                return@onOwned
            }
            // V1.9.108 -- moderation signals: accepted ONLY from the server (a packet WITHOUT a participant), so this branch too sits
            // BEFORE the participant check below (which would drop exactly the packets this branch wants). The strict decode never
            // throws; the length is checked before the bytes are copied.
            if (p3 == CONFERENCE_MODERATION_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..CONFERENCE_MODERATION_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                conferenceModerationPacket(fromParticipant = false, payload = bytes)?.let(onModerationSignal)
                return@onOwned
            }
            // V1.9.127 -- the raised-hand queue: accepted ONLY from the server (a packet WITHOUT a participant), so this branch sits
            // BEFORE the participant check below, like the moderation branch above. Validated and never throwing.
            if (p3 == CONFERENCE_HANDS_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..CONFERENCE_HANDS_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                conferenceHandsPacket(fromParticipant = false, payload = bytes)?.let(onHandQueue)
                return@onOwned
            }
            // V1.9.133 -- the conference timer: the same rule, a branch of its own, also BEFORE the participant check (a packet that carries
            // a sending participant is a forgery of "the time is up" and is dropped here).
            if (p3 == CONFERENCE_TIMER_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..CONFERENCE_TIMER_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                conferenceTimerPacket(fromParticipant = false, payload = bytes)?.let(onTimer)
                return@onOwned
            }
            // V1.9.304 -- the room-poll nudge: server only, a branch of its own BEFORE the participant check. NO payload access at all.
            if (p3 == ROOM_POLL_TOPIC) {
                if (roomPollNudgeAccepted(fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null)) roomPollNudgeThrottle.trigger()
                return@onOwned
            }
            // V1.9.138 -- the temporary floor of the encounter room: the same rule as the timer (server only, a branch of its own BEFORE the
            // participant check). A packet that carries a sending participant is a forgery of "you have the floor" and is dropped here.
            if (p3 == ENCOUNTER_FLOOR_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..ENCOUNTER_FLOOR_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                encounterFloorPacket(fromParticipant = false, payload = bytes)?.let(onEncounterFloor)
                return@onOwned
            }
            // V1.9.166 -- the grid map: the same rule (server only, a branch of its own BEFORE the participant check).
            if (p3 == ENCOUNTER_MAP_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..ENCOUNTER_MAP_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                encounterMapPacket(fromParticipant = false, payload = bytes)?.let(onEncounterMap)
                return@onOwned
            }
            // V1.9.362 -- the proximity-audio state: the same rule (server only, a branch of its own BEFORE the participant check).
            if (p3 == ENCOUNTER_PROXIMITY_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..ENCOUNTER_PROXIMITY_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                encounterProximityPacket(fromParticipant = false, payload = bytes)?.let(onEncounterProximity)
                return@onOwned
            }
            // V1.9.143 -- the pulpit recording: the same rule (server only, a branch of its own BEFORE the participant check).
            if (p3 == ENCOUNTER_RECORDING_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..ENCOUNTER_RECORDING_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                encounterRecordingPacket(fromParticipant = false, payload = bytes)?.let(onEncounterRecording)
                return@onOwned
            }
            // V1.9.156 -- the capture state of an event room: the same rule, a branch of its own BEFORE the participant check.
            if (p3 == EVENT_CAPTURE_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..EVENT_CAPTURE_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                eventCapturePacket(fromParticipant = false, payload = bytes)?.let(onEventCapture)
                return@onOwned
            }
            // V1.9.280 -- the two packets of the in-room consent: the same rule, a branch of their own BEFORE the participant check.
            if (p3 == EVENT_CAPTURE_ASK_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..EVENT_CAPTURE_ASK_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                if (eventCaptureAskPacket(fromParticipant = false, payload = bytes)) onEventCaptureAsk()
                return@onOwned
            }
            if (p3 == EVENT_CAPTURE_COUNT_TOPIC) {
                val fromParticipant = p1.unsafeCast<RemoteParticipant?>() != null
                if (fromParticipant || payload.length !in 1..EVENT_CAPTURE_COUNT_MAX_PAYLOAD_BYTES) return@onOwned
                val bytes = ByteArray(payload.length) { index -> payload[index] }
                eventCaptureCountPacket(fromParticipant = false, payload = bytes)?.let(onEventCaptureCount)
                return@onOwned
            }
            val participant = p1.unsafeCast<RemoteParticipant?>() ?: return@onOwned
            val topic = p3
            when (topic) {
                CHAT_TOPIC ->
                    runCatching {
                        val json = TextDecoder().decode(payload)
                        val raw = Json.decodeFromString(ConferenceChatMessage.serializer(), json)
                        // Trust boundary, see class KDoc "Chat trust boundary" -- overwrite the
                        // self-reported sender fields with the SDK-verified participant identity/name.
                        onChat(
                            raw.copy(
                                senderMemberId = participant.identity,
                                senderDisplayName = participant.name ?: participant.identity,
                            ),
                        )
                    }
                WHITEBOARD_PREVIEW_TOPIC ->
                    runCatching {
                        val json = TextDecoder().decode(payload)
                        val stroke = Json.decodeFromString(WhiteboardStrokeWireDto.serializer(), json)
                        // See class KDoc "Security-audit fix" -- the ONLY enforcement point for this
                        // transport; a decoded-but-out-of-bounds stroke is silently dropped, never
                        // forwarded.
                        if (!stroke.isStructurallyValid()) return@onOwned
                        onWhiteboardPreview(participant.identity, participant.name ?: participant.identity, stroke)
                    }
                WHITEBOARD_COMMIT_TOPIC ->
                    runCatching {
                        val json = TextDecoder().decode(payload)
                        val stroke = Json.decodeFromString(WhiteboardStrokeWireDto.serializer(), json)
                        // See class KDoc "Security-audit fix".
                        if (!stroke.isStructurallyValid()) return@onOwned
                        onWhiteboardCommit(participant.identity, participant.name ?: participant.identity, stroke)
                    }
                NOTES_COMMIT_TOPIC ->
                    runCatching {
                        val json = TextDecoder().decode(payload)
                        val broadcast = Json.decodeFromString(NoteBlockBroadcastDto.serializer(), json)
                        // Same enforcement-point reasoning as the whiteboard topics above -- see class
                        // KDoc "Notes trust boundary".
                        if (!broadcast.isStructurallyValid()) return@onOwned
                        onNotesCommit(participant.identity, participant.name ?: participant.identity, broadcast)
                    }
                // V1.9.24 -- NO decode, NO payload/participant access: see class KDoc "Vote-nudge trust boundary".
                VOTE_NUDGE_TOPIC -> voteNudgeThrottle.trigger()
                // V1.9.62 -- the sender is the SDK-verified identity, never a payload field; decode() never throws and drops
                // anything over the size cap, so a hostile peer can neither crash this handler nor smuggle a name.
                ENCOUNTER_REACTION_TOPIC ->
                    runCatching {
                        EncounterReactionWire.decode(payload)?.let { onEncounterReaction(participant.identity, it) }
                    }
                // V1.9.127 -- the sender is the SDK-verified identity, never a payload field; decode() never throws.
                CONFERENCE_REACTION_TOPIC ->
                    runCatching {
                        ConferenceReactionWire.decode(payload)?.let { onConferenceReaction(participant.identity, it) }
                    }
                // V1.9.79 -- NO decode: only the length is looked at, the sender is the SDK-verified identity.
                ENCOUNTER_SEAT_NUDGE_TOPIC -> {
                    if (payload.length > ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES) return@onOwned
                    onEncounterSeatNudge(participant.identity)
                }
                else -> return@onOwned
            }
        }
    }

    /**
     * ELB-Test-Fix 2026-09-27 (Befund 7, "Wiederbeitritt Mobil -> Browser bleibt unsichtbar bis zum
     * eigenen Reload") -- re-derives the WHOLE remote roster from the SDK's own authoritative state
     * instead of trusting that every `ParticipantConnected`/`TrackSubscribed` event since [connect]
     * reached `ConferenceScreen.kt`. Fires [onParticipantJoined] once per remote participant currently
     * in [Room.remoteParticipants] and [onRemoteTrack] once per publication that is subscribed AND
     * carries a track -- exactly the two callbacks the live event stream would have fired, so the
     * screen's own `ensureTile`/`setTileVideo` handlers need no second code path. Returns the set of
     * remote identities currently present, so the caller can drop tiles for participants the SDK no
     * longer knows.
     *
     * Why this exists: `livekit-client` 2.21.0 `emitWhenConnected` BUFFERS participant/track events
     * while the room is `Reconnecting` (or `engine.pendingReconnect`) and replays them after
     * `RoomEvent.Reconnected` -- but on a FULL reconnect (`handleSignalRestarted`) it first CLEARS that
     * buffer (`this.bufferedEvents = []`) and re-applies the join response, which updates already-known
     * participants in place WITHOUT re-emitting `ParticipantConnected` for them. A participant who
     * joined during exactly that window (a phone user leaving and re-joining from a browser while
     * this client's own transport briefly resumed) is then known to the SDK but never announced to
     * the UI. Called by `ConferenceScreen.kt` on every `RoomEvent.Reconnected`. Idempotent from the
     * screen's point of view because its `onRemoteTrack` handler detaches before re-attaching.
     * Never throws: a malformed SDK shape only costs this one resync, never the live connection.
     */
    fun resyncRoster(): Set<String> {
        val currentRoom = room ?: return emptySet()
        val present = mutableSetOf<String>()
        runCatching {
            val participantCallback: (dynamic, dynamic) -> Unit = { value, _ ->
                val participant = value.unsafeCast<RemoteParticipant>()
                present += participant.identity
                val displayName = participant.name ?: participant.identity
                onParticipantJoined(participant.identity, displayName)
                val publications = participant.trackPublications
                if (publications != null) {
                    val publicationCallback: (dynamic, dynamic) -> Unit = { pubValue, _ ->
                        val publication = pubValue.unsafeCast<TrackPublication>()
                        val rawTrack = publication.track
                        if (publication.isSubscribed && rawTrack != null) {
                            onRemoteTrack(participant.identity, displayName, rawTrack.unsafeCast<Track>(), publication)
                        }
                    }
                    publications.forEach(publicationCallback)
                }
            }
            currentRoom.remoteParticipants.forEach(participantCallback)
        }.onFailure {
            // SECURITY: static string only, same discipline as every other log line in this class.
            kotlin.js.console.warn("LiveKit roster resync failed; connection stays up -- see resyncRoster KDoc")
        }
        return present
    }

    /**
     * V1.9.120 -- tells the consumer about ONE real arrival or departure (never from [seedRoster] or [resyncRoster], which re-announce
     * people who were already there). The counts come from the SDK's own roster, excluding the person the event is about, so they do not
     * depend on whether the SDK has already updated its map: `others` includes the local participant and excludes recorders.
     */
    private fun reportPresence(
        room: Room,
        participant: RemoteParticipant,
        joined: Boolean,
    ) {
        try {
            val identity = participant.identity
            if (!isPresenceCountable(kindOf(participant), identity)) return
            var others = 1
            val countCallback: (dynamic, dynamic) -> Unit = { value, _ ->
                val other = value.unsafeCast<RemoteParticipant>()
                if (other.identity != identity && isPresenceCountable(kindOf(other), other.identity)) others++
            }
            room.remoteParticipants.forEach(countCallback)
            val event =
                PresenceEvent(
                    identity = identity,
                    countBefore = if (joined) others else others + 1,
                    countAfter = if (joined) others + 1 else others,
                    armed = presence.armed,
                    reconnectingLocally = presence.reconnectingLocally(),
                )
            if (joined) onPresenceJoin(event) else onPresenceLeave(event)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // a failing tone must never disturb the call; static string only (see the other log lines of this class)
            kotlin.js.console.warn("LiveKit presence report failed; connection stays up")
        }
    }

    /** The SDK's participant kind as text (a number or a name), `null` when it reports none. */
    private fun kindOf(participant: dynamic): String? {
        val kind = participant.kind
        return if (kind == null || kind == undefined) null else "$kind"
    }

    /** See class KDoc "Roster-seeding gotcha". */
    private fun seedRoster(room: Room) {
        val forEachCallback: (dynamic, dynamic) -> Unit = { value, _ ->
            val participant = value.unsafeCast<RemoteParticipant>()
            onParticipantJoined(participant.identity, participant.name ?: participant.identity)
        }
        room.remoteParticipants.forEach(forEachCallback)
    }

    /**
     * See class KDoc "Local self-view" and "[setCamera]/[setMicrophone]/[setScreenShare] now throw
     * on a null [room]".
     *
     * **Review fix (GitHub Issue #2 review, "dupliziertes + falsch formuliertes Fehler-Toast")** --
     * returns a [ConferenceDeviceFailure] instead of letting `setCameraEnabled`'s rejection
     * propagate, same "classify the failure locally, never let the caller's generic `guarded {}`
     * show an untranslated raw browser error" discipline [switchDevice] already established. The
     * underlying `RoomEvent.MediaDevicesError` this failure ALSO triggers (LiveKit's
     * `setTrackEnabled` emits it SYNCHRONOUSLY, before this `catch` ever runs -- verified against
     * the vendored `livekit-client.esm.mjs`, `setTrackEnabled` is the SOLE trigger of that event for
     * `microphone`/`camera`, `Room.switchActiveDevice` never routes through it) is deliberately left
     * un-toasted by `ConferenceScreen.kt`'s `onMediaDevicesError` handler now -- this return value is
     * the caller's sole, accurately-worded ("activation" failed, never "switch" failed, since this
     * method is never reached from a dropdown device switch) signal, both for the initial join-time
     * enable and every mic/camera button click.
     */
    suspend fun setCamera(enabled: Boolean): ConferenceDeviceFailure? {
        if (!publishEnabled) return publishLockedFailure()
        // Race-condition fix (review, GitHub Issue #2 review round 2): a null `room` is now returned
        // as an ordinary `ConferenceDeviceFailure.OTHER`, NOT thrown. Throwing here would escape this
        // method's own try/catch and be caught only by the call site's outer `guarded {}`
        // (`AppState.kt`), which returns `null` for EVERY caught `Throwable` -- the exact same `null`
        // this method's own contract uses to mean SUCCESS since the round-1 review fix (see class
        // KDoc "[setCamera]/[setMicrophone]/[setScreenShare] now throw on a null [room]"). `room` can
        // legitimately turn `null` between a button click starting this coroutine and this line
        // running, because `disconnect()` (see below) sets it AFTER awaiting -- e.g. a moderator ends
        // the call, or the participant clicks "leave" right after clicking the mic/camera button. The
        // old "throw unconditionally" shape made that race read as an accurate failure (any exception
        // meant "did not happen"); the round-1 fix inverted the meaning of `guarded {}`'s `null` for
        // the NORMAL error path but left THIS one exceptional throw still routed through the same
        // `guarded {}`, so it now collides with the new "null == success" convention and the
        // mic/camera button handlers in `ConferenceScreen.kt` flip to a false "on" state for a device
        // that was never touched. Returning a typed failure directly keeps this method's own
        // null-means-success contract true regardless of WHICH failure path is taken, and gives the
        // caller the same accurate, translated toast (`conferenceDeviceEnableErrorMessage`) a real
        // device error would.
        val currentRoom = room ?: return ConferenceDeviceFailure.OTHER
        return try {
            val result = currentRoom.localParticipant.setCameraEnabled(enabled).await()
            val rawTrack = if (enabled) result?.track else null
            onLocalVideoTrack(if (rawTrack != null) rawTrack.unsafeCast<Track>() else null)
            null
        } catch (e: Throwable) {
            classifyDeviceFailure(e.asDynamic())
        }
    }

    /** The raw `LocalVideoTrack` of the running video bubble (V1.9.365); `null` while the bubble is off. */
    private var tableCameraTrack: dynamic = null

    /**
     * V1.9.365 -- the voluntary video bubble at an encounter table. `true` publishes ONE low layer (320x240, 15 fps, at most 150 kbit/s, no
     * simulcast, [ENCOUNTER_VIDEO_BUBBLE_WIDTH_PX] etc.), after capture it clamps the track with `max` constraints and REFUSES a picture whose
     * reported size is still above [ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX] (some browsers ignore `ideal`; the server would otherwise mute an honest
     * person). `false` unpublishes AND stops the capture (the camera light goes out). `null` = success. The camera is never restored by a reconnect.
     * The browser asks for the permission only now, on the click. [setCamera] (the conference) is untouched.
     */
    suspend fun setTableCamera(enabled: Boolean): TableCameraFailure? {
        val currentRoom = room
        if (!enabled) {
            val track = tableCameraTrack
            tableCameraTrack = null
            if (track != null && track != undefined) {
                try {
                    currentRoom?.localParticipant?.unpublishTrack(track, true)?.await()
                } catch (e: Throwable) {
                    // the capture is stopped below regardless
                }
                try {
                    track.mediaStreamTrack?.stop()
                } catch (e: Throwable) {
                    // already stopped
                }
            }
            onLocalVideoTrack(null)
            return null
        }
        if (!publishEnabled) {
            kotlin.js.console.warn("LiveKit publish is disabled for this session")
            return TableCameraFailure.OTHER
        }
        if (currentRoom == null) return TableCameraFailure.OTHER
        var captured: dynamic = null
        return try {
            val resolution = js("({})")
            resolution.width = ENCOUNTER_VIDEO_BUBBLE_WIDTH_PX
            resolution.height = ENCOUNTER_VIDEO_BUBBLE_HEIGHT_PX
            resolution.frameRate = ENCOUNTER_VIDEO_BUBBLE_FPS
            val capture = js("({})")
            capture.resolution = resolution
            // Capture FIRST, publish afterwards: LiveKit reports the track size to the server once, at publish time (never updated later),
            // so a picture that is too large must be refused before it is published -- otherwise the server mutes an honest person.
            val raw = createLocalVideoTrack(capture).await()
            captured = raw
            if (raw == null || raw == undefined) return TableCameraFailure.OTHER
            val mediaTrack = raw.mediaStreamTrack
            try {
                val maxWidth = js("({})")
                maxWidth.max = ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX
                val maxHeight = js("({})")
                maxHeight.max = ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX
                val maxRate = js("({})")
                maxRate.max = ENCOUNTER_VIDEO_BUBBLE_FPS
                val limits = js("({})")
                limits.width = maxWidth
                limits.height = maxHeight
                limits.frameRate = maxRate
                (mediaTrack.applyConstraints(limits) as Promise<dynamic>).await()
            } catch (e: Throwable) {
                // a browser that refuses the clamp is judged by its reported size below
            }
            val settings = mediaTrack.getSettings()
            val width = (settings.width as? Number)?.toInt() ?: 0
            val height = (settings.height as? Number)?.toInt() ?: 0
            if (width > ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX || height > ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX) {
                stopCapture(raw)
                return TableCameraFailure.TOO_LARGE
            }
            val encoding = js("({})")
            encoding.maxBitrate = ENCOUNTER_VIDEO_BUBBLE_MAX_BITRATE
            encoding.maxFramerate = ENCOUNTER_VIDEO_BUBBLE_FPS
            val publish = js("({})")
            publish.simulcast = false
            publish.videoEncoding = encoding
            publish.source = "camera"
            currentRoom.localParticipant.publishTrack(raw, publish).await()
            tableCameraTrack = raw
            onLocalVideoTrack(raw.unsafeCast<Track>())
            null
        } catch (e: Throwable) {
            if (captured != null && captured != undefined) stopCapture(captured)
            tableCameraTrack = null
            when (MediaDeviceFailure.getFailure(e.asDynamic())) {
                MediaDeviceFailure.PermissionDenied -> TableCameraFailure.PERMISSION_DENIED
                MediaDeviceFailure.NotFound -> TableCameraFailure.NOT_FOUND
                MediaDeviceFailure.DeviceInUse -> TableCameraFailure.DEVICE_IN_USE
                else -> TableCameraFailure.OTHER
            }
        }
    }

    private fun stopCapture(track: dynamic) {
        try {
            track.stop()
        } catch (e: Throwable) {
            try {
                track.mediaStreamTrack?.stop()
            } catch (e2: Throwable) {
                // already stopped
            }
        }
    }

    /** See class KDoc "[setCamera]/[setMicrophone]/[setScreenShare] now throw on a null [room]" and
     * [setCamera]'s own KDoc for the review fix this mirrors, including the round-2 race-condition
     * fix ("a null `room` is now returned...") -- identical reasoning applies here verbatim. */
    suspend fun setMicrophone(enabled: Boolean): ConferenceDeviceFailure? {
        if (!publishEnabled) return publishLockedFailure()
        val currentRoom = room ?: return ConferenceDeviceFailure.OTHER
        return try {
            currentRoom.localParticipant.setMicrophoneEnabled(enabled).await()
            null
        } catch (e: Throwable) {
            classifyDeviceFailure(e.asDynamic())
        }
    }

    // ── V1.9.138: the microphone of a listener who was given the floor ──────────────────────────────────────────

    /**
     * V1.9.138 -- `true` only between [openFloorMicrophone] and [closeFloorMicrophone]: the one narrow way in which a session with
     * `publishEnabled = false` (an encounter listener) may switch its MICROPHONE on, and only because the server raised the permission of
     * this very connection. Camera, screen share and the device calls stay locked.
     */
    private var floorMicrophoneOpen = false

    internal fun openFloorMicrophone() {
        floorMicrophoneOpen = true
    }

    /**
     * Closes the floor microphone for good: the flag falls and the track is UNPUBLISHED (not merely muted), so no silent leftover track
     * stays behind that the server's poller would count as a violation after its grace period. Never throws.
     */
    internal suspend fun closeFloorMicrophone() {
        floorMicrophoneOpen = false
        val currentRoom = room ?: return
        try {
            val local: dynamic = currentRoom.localParticipant
            val track = local.getTrackPublication("microphone")?.track
            if (track != null && track != undefined) local.unpublishTrack(track, true).unsafeCast<Promise<Any?>>().await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // nothing to report: the server revokes the right and mutes the track on its own
        }
    }

    /** Switches the microphone on (`true`) or ends it ([closeFloorMicrophone]); a typed refusal unless [openFloorMicrophone] was called. */
    internal suspend fun setFloorMicrophone(enabled: Boolean): ConferenceDeviceFailure? {
        if (!enabled) {
            closeFloorMicrophone()
            return null
        }
        if (!floorMicrophoneOpen) return publishLockedFailure()
        val currentRoom = room ?: return ConferenceDeviceFailure.OTHER
        return try {
            currentRoom.localParticipant.setMicrophoneEnabled(true).await()
            null
        } catch (e: Throwable) {
            classifyDeviceFailure(e.asDynamic())
        }
    }

    // ── V1.9.114: optional noise suppression of the own microphone ─────────────────────────────────────────

    /** The session's OWN audio context for the filter (48 kHz). Created on the first switch-on, closed on [disconnect]. Never the room's `webAudioMix`. */
    private var noiseAudioContext: dynamic = null

    /** Test seam: builds the audio context (`null` = this browser has none). The real one asks for 48 kHz, which RNNoise needs. */
    internal var noiseAudioContextFactory: () -> dynamic = {
        // V1.9.124: a context warmed up inside the person's join click (instance default) is handed over to this session once
        val warm: dynamic =
            network.lapis.cloud.client.NoiseSuppressionWarmup
                .take()
        if (warm == null || warm == undefined) browserNoiseAudioContext() else warm
    }

    /** V1.9.124 -- counts the attach attempts; a late `setProcessor` of an abandoned attempt may only undo itself, never a newer one. */
    private var noiseAttachGeneration = 0

    /** Test seam: builds the LiveKit processor object ([asLiveKitProcessor] of a [RnnoiseTrackProcessor]). */
    internal var noiseProcessorFactory: () -> dynamic =
        { RnnoiseTrackProcessor().asLiveKitProcessor { failure -> noiseRuntimeFailureListener?.invoke(failure) } }

    /**
     * V1.9.119 -- who hears of a failure AFTER the filter was in place (a device change the processor could not follow). A field of the session,
     * because [noiseSuppressionChain] returns a new object each time; the chain objects only write here.
     */
    internal var noiseRuntimeFailureListener: ((NoiseSuppressionFailure) -> Unit)? = null

    /** V1.9.119 -- how long `resume()` of the filter's context may take. Chrome leaves it pending (neither resolved nor rejected) without a gesture. */
    internal var noiseResumeTimeoutMs: Long = NOISE_CONTEXT_RESUME_TIMEOUT_MS

    private fun localMicrophoneTrack(): LocalAudioTrack? {
        val currentRoom = room ?: return null
        val publication = currentRoom.localParticipant.asDynamic().getTrackPublication("microphone")
        val track = publication?.track
        return if (track == null || track == undefined) null else track.unsafeCast<LocalAudioTrack>()
    }

    /**
     * The microphone's filter chain, or `null` while no microphone track exists (the filter is then only remembered, [onLocalMicrophoneTrackPublished]
     * applies it). No `unpublish`, no mute change: the same track keeps being sent, a processor is put in front of it ([LocalAudioTrack.setProcessor]).
     */
    internal fun noiseSuppressionChain(): NoiseSuppressionChain? {
        if (!publishEnabled) return null
        localMicrophoneTrack() ?: return null
        return SessionNoiseSuppressionChain()
    }

    private fun ensureNoiseAudioContext(): dynamic {
        val existing = noiseAudioContext
        if (existing != null && existing != undefined && existing.state != "closed") return existing
        val created = runCatching { noiseAudioContextFactory() }.getOrNull()
        noiseAudioContext = if (created == undefined) null else created
        return noiseAudioContext
    }

    private fun closeNoiseAudioContext() {
        val ctx = noiseAudioContext
        noiseAudioContext = null
        if (ctx != null && ctx != undefined) runCatching { ctx.close() }
    }

    private inner class SessionNoiseSuppressionChain : NoiseSuppressionChain {
        override fun prepare() {
            // inside the click: the context is created and resumed here so the browser's autoplay rule is met
            val ctx = ensureNoiseAudioContext()
            if (ctx != null && ctx != undefined) runCatching { ctx.resume() }
        }

        override suspend fun attach(): NoiseSuppressionFailure? {
            val track = localMicrophoneTrack() ?: return null
            val ctx = ensureNoiseAudioContext()
            if (ctx == null || ctx == undefined) return NoiseSuppressionFailure(NoiseSuppressionUnavailable.NO_AUDIO_CONTEXT)
            // Without a gesture Chrome leaves resume() PENDING (neither resolved nor rejected), so the wait is bounded; a context that does
            // not run delivers SILENCE (the person would be muted without a word), so the state is checked, not hoped for.
            try {
                withTimeoutOrNull(noiseResumeTimeoutMs) { ctx.resume().unsafeCast<Promise<dynamic>>().await() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // a rejected promise: the state check below decides
            }
            if (ctx.state !=
                "running"
            ) {
                return NoiseSuppressionFailure(NoiseSuppressionUnavailable.CONTEXT_NOT_RUNNING, null, "state=${ctx.state}")
            }
            if (ctx.sampleRate != NoiseSuppressionAssets.SAMPLE_RATE) {
                return NoiseSuppressionFailure(NoiseSuppressionUnavailable.SAMPLE_RATE, null, "rate=${ctx.sampleRate}")
            }
            try {
                track.setAudioContext(ctx)
            } catch (e: Throwable) {
                return failureOf(NoiseSuppressionUnavailable.SET_PROCESSOR, e)
            }
            val installed = track.getProcessor()
            if (installed != null && installed != undefined && installed.name == RNNOISE_LIVEKIT_PROCESSOR_NAME) return null
            val generation = ++noiseAttachGeneration
            var pending: Promise<dynamic>? = null
            return try {
                pending = track.setProcessor(noiseProcessorFactory()).unsafeCast<Promise<dynamic>>()
                pending.await()
                if (ctx.state != "running") {
                    runCatching { track.stopProcessor().await() }
                    NoiseSuppressionFailure(NoiseSuppressionUnavailable.CONTEXT_NOT_RUNNING, null, "state=${ctx.state}")
                } else {
                    null
                }
            } catch (e: CancellationException) {
                // V1.9.124: the controller gave up (timeout) but the browser promise may still finish and install the filter after the
                // switch says "unavailable". If it does (and no newer attempt started), take it out again: no half-installed filter.
                val late = pending
                if (late != null) {
                    runCatching {
                        late.then(
                            onFulfilled = { _: dynamic ->
                                if (generation == noiseAttachGeneration) runCatching { track.stopProcessor() }
                                Unit
                            },
                            onRejected = { _: Throwable -> Unit },
                        )
                    }
                }
                throw e
            } catch (e: Throwable) {
                runCatching { track.stopProcessor().await() }
                (e as? NoiseSuppressionStageException)?.failure ?: failureOf(NoiseSuppressionUnavailable.SET_PROCESSOR, e)
            }
        }

        override fun diagnostics(trigger: String): NoiseSuppressionDiagnostics {
            val ctx = noiseAudioContext
            val ctxState = runCatching { (ctx?.state as? String) }.getOrNull()
            val ctxRate = runCatching { ctx?.sampleRate as? Number }.getOrNull()
            // ONLY the numbers: label, deviceId and groupId of the track are never read
            val settings = runCatching { localMicrophoneTrack()?.asDynamic()?.mediaStreamTrack?.getSettings() }.getOrNull()
            val trackRate = runCatching { settings?.sampleRate as? Number }.getOrNull()
            val trackChannels = runCatching { settings?.channelCount as? Number }.getOrNull()
            return NoiseSuppressionDiagnostics(trigger, ctxState, ctxRate, trackRate, trackChannels)
        }

        override fun setRuntimeFailureListener(listener: ((NoiseSuppressionFailure) -> Unit)?) {
            noiseRuntimeFailureListener = listener
        }

        override suspend fun detach() {
            val track = localMicrophoneTrack() ?: return
            val installed = track.getProcessor()
            if (installed == null || installed == undefined) return
            track.stopProcessor().await()
        }

        override suspend fun setBrowserNoiseSuppression(enabled: Boolean) {
            val track = localMicrophoneTrack() ?: return
            val constraints: dynamic = js("({})")
            constraints.noiseSuppression = enabled
            // echoCancellation and autoGainControl are deliberately NOT in this object: they stay as they are
            track.applyConstraints(constraints).await()
        }
    }

    /**
     * See class KDoc "[setCamera]/[setMicrophone]/[setScreenShare] now throw on a null [room]".
     *
     * V1.9.354: passes `selfBrowserSurface = "include"` so that the conference tab itself can be picked (Chrome and Edge leave
     * the current tab out otherwise); other browsers ignore the key. No other capture option is set, so audio and resolution stay
     * on the SDK defaults. The SDK ignores the options when switching the share off.
     */
    suspend fun setScreenShare(enabled: Boolean) {
        if (!publishEnabled) {
            publishLockedFailure()
            return
        }
        val currentRoom = room ?: throw IllegalStateException("setScreenShare called with no active room")
        currentRoom.localParticipant
            .setScreenShareEnabled(enabled, obj<ScreenShareCaptureOptions> { selfBrowserSurface = "include" })
            .await()
    }

    /**
     * V1.3.x Geräteauswahl -- enumerates every currently available [kind] device. Same "throws on a
     * null [room]" discipline as [setCamera]/[setMicrophone]/[setScreenShare] -- without an active
     * room, a device list serves no purpose in this class.
     *
     * [Room.getLocalDevices] is called with `requestPermissions = false` on every invocation --
     * SECURITY: by the time this is ever called (see `ConferenceScreen.kt`'s own call site, right
     * after the initial `setMicrophone(true)`/`setCamera(true)`), the one browser permission prompt
     * this screen needs has already resolved (or been denied). A `true` here would trigger a SECOND,
     * confusing permission prompt for no reason.
     *
     * [MediaDeviceInfo.kind] is read via [kotlin.js.unsafeCast], never `==`/`.toString()` against a
     * `String` -- see `LiveKitJs.kt`'s file KDoc "device-kind strings, never MediaDeviceKind" for
     * why: whatever Kotlin/JS's `org.w3c.dom.mediacapture.MediaDeviceKind` binding does internally,
     * `unsafeCast` reads the raw runtime value the browser itself produced (spec-guaranteed to be
     * exactly [kind]'s own [ConferenceDeviceKind.jsKind] literal), sidestepping that question
     * entirely.
     */
    suspend fun listDevices(kind: ConferenceDeviceKind): List<ConferenceDeviceOption> = listDevicesWithRawCount(kind).usable

    /** V1.9.169 -- whether this session publishes media at all (false for an encounter listener: no device block is ever shown). */
    val publishesMedia: Boolean get() = publishEnabled

    /**
     * V1.9.169 -- like [listDevices], but also reports how many entries of [kind] the browser returned in total. Without camera/microphone
     * permission those entries carry blank `deviceId`s (dropped by [conferenceUsableDeviceOptions]); the difference is how the screen tells
     * "no access yet" from "no such device". Only `deviceId` and label of usable entries leave this function.
     */
    suspend fun listDevicesWithRawCount(kind: ConferenceDeviceKind): DeviceEnumeration {
        if (!publishEnabled) return DeviceEnumeration(emptyList(), 0)
        val currentRoom = room ?: throw IllegalStateException("listDevices called with no active room")
        // Room.getLocalDevices is a static (companion object) member -- independent of currentRoom --
        // but the guard above stays: enumerating devices outside an active call serves no purpose for
        // this class, and mirrors setCamera/setMicrophone/setScreenShare's own discipline.
        val raw = Room.getLocalDevices(kind.jsKind, false).await()
        val ofKind =
            raw
                .filter { it.kind.unsafeCast<String>() == kind.jsKind }
                .map { ConferenceDeviceOption(it.deviceId, it.label) }
        // V1.4.19 -- ohne erteilte Kamera-/Mikrofonfreigabe liefert `enumerateDevices()` leere
        // `deviceId`s; solche Einträge sind keine wählbaren Geräte (siehe `conferenceUsableDeviceOptions`).
        return conferenceDeviceEnumeration(ofKind)
    }

    /** V1.3.x Geräteauswahl -- pure synchronous read, `null` if [room] is absent or LiveKit does not
     * yet know an active device for [kind] (e.g. before the first publish attempt has resolved). */
    fun activeDeviceId(kind: ConferenceDeviceKind): String? =
        // V1.4.19 -- ein blanker LiveKit-Wert ist nie eine Auswahl (siehe `conferenceUsableDeviceOptions`).
        if (publishEnabled) room?.getActiveDevice(kind.jsKind)?.takeIf { it.isNotBlank() } else null

    /**
     * V1.3.x Geräteauswahl -- switches the currently active [kind] device to [deviceId]. Returns
     * `null` on success, a [ConferenceDeviceFailure] on failure -- deliberately NOT a `Boolean`, so
     * the caller (`ConferenceScreen.kt`'s `select.subscribe {}` handler) can show a kind-specific
     * German error message without a second round of failure classification.
     *
     * Two independent failure shapes exist, both handled here: (a) [Room.switchActiveDevice]'s
     * Promise REJECTS -- verified against the compiled `livekit-client.esm.mjs`, a mismatched
     * `exact`-constrained device (or a genuine `getUserMedia` failure such as permission revoked
     * mid-call) makes the underlying device-apply call throw, and `switchActiveDevice` re-throws it
     * verbatim rather than swallowing it into a `false` resolution; (b) the Promise resolves but with
     * `false` -- kept as an explicit branch for robustness even though no currently-known
     * `livekit-client` 2.21.0 code path produces it for an `exact = true` call (this method's own
     * default), mapped to [ConferenceDeviceFailure.OTHER] since there is no error object to classify
     * in that case.
     *
     * [exact] is always `true` (the JS-side default) -- deliberately not the "best-effort,
     * fall back to a different device silently" mode: a participant who explicitly picked a device
     * from the dropdown must either get exactly that device or a visible failure, never a silent
     * substitution.
     */
    suspend fun switchDevice(
        kind: ConferenceDeviceKind,
        deviceId: String,
    ): ConferenceDeviceFailure? {
        if (!publishEnabled) return publishLockedFailure()
        val currentRoom = room ?: throw IllegalStateException("switchDevice called with no active room")
        // V1.4.19 -- Defense in depth: LiveKit wird nie mit `exact: ""` gerufen (OverconstrainedError; und
        // `switchActiveDevice` würde die blanke ID als Capture-Default merken und spätere
        // `setCamera`/`setMicrophone`-Aufrufe verseuchen). Der Aufrufer filtert bereits.
        if (deviceId.isBlank()) return ConferenceDeviceFailure.OTHER
        return try {
            val ok = currentRoom.switchActiveDevice(kind.jsKind, deviceId, true).await()
            if (ok) null else ConferenceDeviceFailure.OTHER
        } catch (e: Throwable) {
            classifyDeviceFailure(e.asDynamic())
        }
    }

    /** V1.3.x Geräteauswahl -- the ONE place `MediaDeviceFailure.getFailure(...)`'s four string
     * constants get mapped to [ConferenceDeviceFailure]. `getFailure` returning `null`/an
     * unrecognized value (a JS `Error` this classifier itself does not know how to categorize) falls
     * back to [ConferenceDeviceFailure.OTHER], never propagated as an exception -- this function is
     * called from [switchDevice]'s `catch` block, [setCamera]'s/[setMicrophone]'s `catch` blocks
     * (review fix, see their own KDoc), and the [RoomEvent.MediaDevicesError] handler in
     * [wireEvents], none of which has anywhere further to throw to. */
    private fun classifyDeviceFailure(error: dynamic): ConferenceDeviceFailure =
        when (MediaDeviceFailure.getFailure(error)) {
            MediaDeviceFailure.PermissionDenied -> ConferenceDeviceFailure.PERMISSION_DENIED
            MediaDeviceFailure.NotFound -> ConferenceDeviceFailure.NOT_FOUND
            MediaDeviceFailure.DeviceInUse -> ConferenceDeviceFailure.DEVICE_IN_USE
            else -> ConferenceDeviceFailure.OTHER
        }

    /** V1.9.62 -- the one [publishEnabled] refusal: a static warning (never an identity, name or room), a typed failure instead of a throw. */
    private fun publishLockedFailure(): ConferenceDeviceFailure {
        kotlin.js.console.warn("LiveKit publish is disabled for this session")
        return ConferenceDeviceFailure.OTHER
    }

    /**
     * V1.9.62 Begegnungsraum -- sends one [EncounterReaction] as a RELIABLE data packet on [ENCOUNTER_REACTION_TOPIC]. The payload is
     * `{"r":"<NAME>"}` only (see [EncounterReactionWire.encode]): no sender, no name, no time. The receivers attribute it to the
     * SDK-verified identity of the packet. A no-op without a room. Whether the LiveKit token may publish data at all
     * (`canPublishData`, withdrawn when a steward silences the person) is the SERVER's grant -- a publish by a silenced person is dropped by
     * LiveKit, the UI disables the buttons so it is not even tried.
     */
    suspend fun sendEncounterReaction(reaction: EncounterReaction) {
        val currentRoom = room ?: return
        val options =
            obj<PublishDataOptions> {
                reliable = true
                topic = ENCOUNTER_REACTION_TOPIC
            }
        currentRoom.localParticipant.publishData(EncounterReactionWire.encode(reaction), options).await()
    }

    /**
     * V1.9.127 -- sends one [ConferenceReaction] as a RELIABLE data packet on [CONFERENCE_REACTION_TOPIC]. The payload is `{"r":"<NAME>"}`
     * only (see [ConferenceReactionWire.encode]): no sender, no name, no time; the receivers attribute it to the SDK-verified identity of
     * the packet. A no-op without a room. The packet is peer to peer -- the server never sees or counts it.
     */
    suspend fun sendConferenceReaction(reaction: ConferenceReaction) {
        val currentRoom = room ?: return
        val options =
            obj<PublishDataOptions> {
                reliable = true
                topic = CONFERENCE_REACTION_TOPIC
            }
        currentRoom.localParticipant.publishData(ConferenceReactionWire.encode(reaction), options).await()
    }

    /**
     * V1.9.79 -- tells the others "the seats changed, reload the list": a RELIABLE data packet on [ENCOUNTER_SEAT_NUDGE_TOPIC] with the fixed
     * 7-byte payload `{"s":1}` -- no seat, no name, no time. The server stays the authority (the receivers re-query it). A no-op without a
     * room; a silenced person's packet is dropped by LiveKit (the others then see the change at the next 20 s refresh).
     */
    suspend fun sendEncounterSeatNudge() {
        val currentRoom = room ?: return
        val options =
            obj<PublishDataOptions> {
                reliable = true
                topic = ENCOUNTER_SEAT_NUDGE_TOPIC
            }
        currentRoom.localParticipant.publishData(TextEncoder().encode(ENCOUNTER_SEAT_NUDGE_BODY), options).await()
    }

    /** V1.9.62 -- resumes audio blocked by the browser's autoplay policy; call from a click handler. A no-op without a room. */
    suspend fun startAudio() {
        val currentRoom = room ?: return
        currentRoom.startAudio().await()
    }

    suspend fun sendChat(message: ConferenceChatMessage) {
        val currentRoom = room ?: return
        val json = Json.encodeToString(ConferenceChatMessage.serializer(), message)
        val bytes = TextEncoder().encode(json)
        // House convention for building a small JS-object argument (AuthHttp.kt's own `obj<T> {}`
        // usage) -- deliberately not `js("{...}")`, which needs a compile-time string literal and
        // cannot safely reference the [CHAT_TOPIC] constant.
        val options =
            obj<PublishDataOptions> {
                reliable = true
                topic = CHAT_TOPIC
            }
        currentRoom.localParticipant.publishData(bytes, options).await()
    }

    /**
     * V1.0 Wave 7 "Whiteboard" -- UNRELIABLE/lossy/unordered publish (`reliable = false`), the
     * real `livekit-client` SDK's own supported mode this codebase had simply never exercised
     * before this wave (research finding: [PublishDataOptions] already supported it). Correct here
     * because [stroke] is always the CUMULATIVE point list so far (see [WhiteboardStrokeWireDto]
     * KDoc) -- a lost or reordered preview packet self-heals on the very next one, no gap-tracking
     * needed. Fire-and-forget from the caller's perspective; a failure here only means one preview
     * frame did not reach peers, never a durability loss (the RPC `commitStroke` call is what makes
     * a stroke durable, see [network.lapis.cloud.shared.rpc.IConferenceWhiteboardService.commitStroke]
     * KDoc "double-write").
     */
    suspend fun sendWhiteboardPreview(stroke: WhiteboardStrokeWireDto) {
        val currentRoom = room ?: return
        val json = Json.encodeToString(WhiteboardStrokeWireDto.serializer(), stroke)
        val bytes = TextEncoder().encode(json)
        val options =
            obj<PublishDataOptions> {
                reliable = false
                topic = WHITEBOARD_PREVIEW_TOPIC
            }
        currentRoom.localParticipant.publishData(bytes, options).await()
    }

    /**
     * V1.0 Wave 7 "Whiteboard" -- RELIABLE publish, same `reliable = true` posture as [sendChat]:
     * a finished stroke must not silently vanish for other currently-connected participants. See
     * [network.lapis.cloud.shared.rpc.IConferenceWhiteboardService.commitStroke] KDoc
     * "double-write" for why the caller is expected to ALSO call the `commitStroke` RPC alongside
     * this broadcast -- the two are independent and both required.
     */
    suspend fun sendWhiteboardCommit(stroke: WhiteboardStrokeWireDto) {
        val currentRoom = room ?: return
        val json = Json.encodeToString(WhiteboardStrokeWireDto.serializer(), stroke)
        val bytes = TextEncoder().encode(json)
        val options =
            obj<PublishDataOptions> {
                reliable = true
                topic = WHITEBOARD_COMMIT_TOPIC
            }
        currentRoom.localParticipant.publishData(bytes, options).await()
    }

    /**
     * V1.0 Wave 8 "Geteilte Notizen" -- RELIABLE publish, same posture as [sendWhiteboardCommit]: a
     * successfully committed block edit must not silently vanish for other currently-connected
     * participants. Unlike whiteboard there is no unreliable preview sibling -- see
     * [network.lapis.cloud.shared.rpc.IConferenceNotesService] KDoc "Real-time propagation" for why
     * a block commit is a low-frequency, explicit-action event that does not need one.
     */
    suspend fun sendNotesCommit(broadcast: NoteBlockBroadcastDto) {
        val currentRoom = room ?: return
        val json = Json.encodeToString(NoteBlockBroadcastDto.serializer(), broadcast)
        val bytes = TextEncoder().encode(json)
        val options =
            obj<PublishDataOptions> {
                reliable = true
                topic = NOTES_COMMIT_TOPIC
            }
        currentRoom.localParticipant.publishData(bytes, options).await()
    }

    /**
     * V1.9.24 -- sent by the operator after openVoting/closeVoting/tally succeeded. One zero byte (a
     * zero-length array has SDK edge cases), reliable. Carries no data by design.
     */
    suspend fun sendVoteNudge() {
        val currentRoom = room ?: return
        val options =
            obj<PublishDataOptions> {
                reliable = true
                topic = VOTE_NUDGE_TOPIC
            }
        currentRoom.localParticipant.publishData(Uint8Array(1), options).await()
    }

    /**
     * Audit finding "Race (disconnect() silent no-op during relay-retry teardown)": before this fix,
     * [room] was the ONLY signal this method consulted, so a call landing in the brief window
     * [connect]'s relay-fallback retry holds it `null` (see [connectInFlight] KDoc) silently did
     * nothing -- a connection the caller believed they had just left could go on to establish itself
     * over the forced-relay retry regardless. This method now leaves [disconnectRequestedWhileConnecting]
     * for [connect] to notice for that specific window; every other reason [room] can be `null`
     * (never connected yet, or already cleanly disconnected) is still the pre-existing, correct
     * silent no-op.
     */
    suspend fun disconnect() {
        // V1.9.24 -- a pending trailing nudge must not fire a callback after the user left.
        voteNudgeThrottle.cancel()
        roomPollNudgeThrottle.cancel()
        val currentRoom = room
        if (currentRoom != null) {
            // Deliberately awaited BEFORE nulling [room] (unchanged from the pre-fix ordering): the
            // RoomEvent.Disconnected this call itself provokes must still pass [onOwned]'s identity
            // guard (`self === room`) while it fires during this very await, so `onDisconnected()`
            // still reaches `ConferenceScreen.kt`'s connection-state machine for a caller-initiated
            // leave, exactly as before this fix.
            currentRoom.disconnect().await()
            room = null
            closeNoiseAudioContext()
            return
        }
        if (connectInFlight) {
            disconnectRequestedWhileConnecting = true
        }
    }

    companion object {
        /** Matches [ConferenceChatMessage] KDoc's "topic `lapis-chat`". */
        const val CHAT_TOPIC = "lapis-chat"

        /** V1.0 Wave 7 "Whiteboard" -- in-progress stroke preview, UNRELIABLE (loss is fine, latest-wins), see [sendWhiteboardPreview] KDoc. */
        const val WHITEBOARD_PREVIEW_TOPIC = "lapis-whiteboard-preview"

        /** V1.0 Wave 7 "Whiteboard" -- finished-stroke broadcast, RELIABLE, see [sendWhiteboardCommit] KDoc. */
        const val WHITEBOARD_COMMIT_TOPIC = "lapis-whiteboard-commit"

        /** V1.0 Wave 8 "Geteilte Notizen" -- committed block-edit broadcast, RELIABLE, see [sendNotesCommit] KDoc. */
        const val NOTES_COMMIT_TOPIC = "lapis-notes-commit"

        /** V1.9.24 -- data-less "re-query the voting state" signal, see [sendVoteNudge] KDoc. */
        const val VOTE_NUDGE_TOPIC = "lapis-vote-nudge"

        /** V1.9.79 -- the fixed body of the seat nudge (7 bytes, within [ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES]). */
        internal const val ENCOUNTER_SEAT_NUDGE_BODY = "{\"s\":1}"
    }
}

/**
 * V1.9.71 -- while the call is shown as a small floating window, only the big picture needs medium quality, the strip needs low and the
 * full view high. `false` switches the whole adaptation off: every picture then keeps whatever quality the SDK negotiated (only the pictures
 * that are visible are rendered, nothing more).
 */
internal const val FLOAT_ADAPTS_REMOTE_QUALITY = true

/** V1.9.119 -- the longest wait for `resume()` of the filter's audio context before it counts as "not running". */
internal const val NOISE_CONTEXT_RESUME_TIMEOUT_MS = 2_000L

/** V1.9.114 -- the real audio context of the noise suppression: 48 kHz (what RNNoise needs), low latency; `null` when the browser has none. */
internal fun browserNoiseAudioContext(): dynamic {
    val scope = window.asDynamic()
    val constructor = scope.AudioContext ?: scope.webkitAudioContext
    if (constructor == null || constructor == undefined) return null
    val options: dynamic = js("({})")
    options.sampleRate = NoiseSuppressionAssets.SAMPLE_RATE
    options.latencyHint = "interactive"
    return js("Reflect").construct(constructor, arrayOf(options))
}

/**
 * Asks the SFU for [quality] (0 = low, 1 = medium, 2 = high) of a SUBSCRIBED remote video [publication]. Only an `UpdateTrackSettings`
 * message is sent: no re-subscription, no new `TrackSubscribed`, so the `<video>` element stays the same. Not a log line, not an exception:
 * returns whether the request was handed to the SDK.
 */
internal fun requestRemoteVideoQuality(
    publication: TrackPublication,
    quality: Int,
): Boolean {
    if (!FLOAT_ADAPTS_REMOTE_QUALITY) return false
    if (quality !in 0..2) return false
    if (!publication.isSubscribed) return false
    if (jsTypeOf(publication.asDynamic().setVideoQuality) != "function") return false
    return runCatching { publication.unsafeCast<RemoteVideoQualityControl>().setVideoQuality(quality) }.isSuccess
}

/**
 * V1.9.95 -- the pure acceptance rule of a blessing packet: it must come from the server (no participant) and be 1..[ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES]
 * bytes long. Nothing of the payload is read.
 */
internal fun encounterBlessingPacketAccepted(
    fromParticipant: Boolean,
    payloadLength: Int,
): Boolean = !fromParticipant && payloadLength in 1..ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES

/**
 * V1.9.96 -- the pure acceptance rule of a bell packet: it must come from the server (no participant) and be 1..[ENCOUNTER_BELL_MAX_PAYLOAD_BYTES]
 * bytes long. Nothing of the payload is read, so a participant cannot forge the bell.
 */
internal fun encounterBellPacketAccepted(
    fromParticipant: Boolean,
    payloadLength: Int,
): Boolean = !fromParticipant && payloadLength in 1..ENCOUNTER_BELL_MAX_PAYLOAD_BYTES

/**
 * V1.9.108 -- reads the OWN permission off the SDK and applies [microphoneAllowedByPermission]. An unknown permission (not yet received)
 * counts as allowed: the button must not be locked on a guess, and the server still enforces the lock.
 */
private fun localMicrophoneAllowed(room: Room): Boolean {
    val permissions: dynamic = room.localParticipant.permissions
    if (permissions == null || permissions == undefined) return true
    val canPublish = permissions.canPublish.unsafeCast<Boolean?>() == true
    val rawSources: dynamic = permissions.canPublishSources
    val sources: List<Int> =
        if (rawSources == null || rawSources == undefined) emptyList() else rawSources.unsafeCast<Array<Int>>().toList()
    return microphoneAllowedByPermission(canPublish = canPublish, publishSources = sources)
}

/**
 * V1.9.282 -- reads the OWN permission off the SDK and applies [screenShareAllowedByPermission]. Unlike [localMicrophoneAllowed], an unknown
 * permission counts as NOT allowed: the screen share button must never appear on a guess.
 */
private fun localScreenShareAllowed(room: Room): Boolean {
    val permissions: dynamic = room.localParticipant.permissions
    if (permissions == null || permissions == undefined) return false
    val canPublish = permissions.canPublish.unsafeCast<Boolean?>() == true
    val rawSources: dynamic = permissions.canPublishSources
    val sources: List<Int> =
        if (rawSources == null || rawSources == undefined) emptyList() else rawSources.unsafeCast<Array<Int>>().toList()
    return screenShareAllowedByPermission(canPublish = canPublish, publishSources = sources)
}
