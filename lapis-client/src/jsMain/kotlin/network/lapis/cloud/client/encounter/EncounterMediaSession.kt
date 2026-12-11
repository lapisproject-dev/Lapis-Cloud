package network.lapis.cloud.client.encounter

import network.lapis.cloud.client.NoiseSuppressionChain
import network.lapis.cloud.client.livekit.ConferenceConnectFailure
import network.lapis.cloud.client.livekit.ConferenceDeviceFailure
import network.lapis.cloud.client.livekit.ConferenceDeviceKind
import network.lapis.cloud.client.livekit.ConferenceDeviceOption
import network.lapis.cloud.client.livekit.DisconnectCause
import network.lapis.cloud.client.livekit.LiveKitRoomSession
import network.lapis.cloud.client.livekit.Room
import network.lapis.cloud.client.livekit.RoomOptions
import network.lapis.cloud.client.livekit.TableCameraFailure
import network.lapis.cloud.client.livekit.Track
import network.lapis.cloud.client.livekit.TrackPublication
import network.lapis.cloud.shared.domain.ConferenceChatMessage
import network.lapis.cloud.shared.domain.EncounterEntryDto
import network.lapis.cloud.shared.domain.EncounterFloorSignal
import network.lapis.cloud.shared.domain.EncounterMapPacket
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.EncounterReaction
import network.lapis.cloud.shared.domain.EncounterRecordingSignal
import network.lapis.cloud.shared.domain.EncounterTableTokenDto

/**
 * V1.9.62 Begegnungsraum (B2) -- THE place where the listen-only rule of the congregation is enforced on the client, in three layers:
 *
 * 1. **The server** mints the LiveKit token with `canPublish = false` for everybody who is not an office holder (the real lock; a
 *    client cannot override it).
 * 2. **The type**: a congregation member gets an [EncounterListenerSession], an interface WITHOUT any media method. There is nothing
 *    to call to switch a camera or microphone on -- the code that could do it does not compile for a listener. Only an entry with
 *    `canPublish = true` yields an [EncounterSpeakerSession].
 * 3. **The runtime flag**: `LiveKitRoomSession(publishEnabled = entry.canPublish)` makes the underlying session refuse every media call
 *    and every device enumeration even if layer 2 were bypassed.
 *
 * `ClientEncounterPrivacyTripwireTest` additionally pins that `getUserMedia`/`setCamera`/`setMicrophone`/`enumerateDevices` appear in
 * the encounter code only here and in [EncounterPulpitControls].
 */
internal interface EncounterListenerSession {
    /** Connects to the room. `null` = connected, otherwise why not. Publishes nothing, whatever the role. */
    suspend fun connect(): ConferenceConnectFailure?

    /** Sends a reaction; `false` (and nothing sent) when the person may not publish data (silenced). */
    suspend fun sendReaction(reaction: EncounterReaction): Boolean

    /** Sends a chat line (the caller already trimmed and capped it); `false` when the person may not publish data. */
    suspend fun sendChat(text: String): Boolean

    /**
     * V1.9.79: tells the others to reload the seat list (content-free nudge, no seat, no name); `false` (nothing sent) when the person may
     * not publish data. Not a media call: the listener/speaker type split is unaffected.
     */
    suspend fun sendSeatNudge(): Boolean

    /** Resumes audio blocked by the browser's autoplay policy (call from a click). */
    suspend fun startAudio()

    /**
     * V1.9.138 -- THE one media call of a listener: the MICROPHONE, and only while the server gave the floor (the [grant] comes from a
     * server packet, see [FloorGrant]). `true` switches it on (a typed refusal if the browser says no), `false` ends it. There is
     * deliberately no camera, no screen share and no device call for a listener.
     */
    suspend fun floorMicrophone(
        grant: FloorGrant,
        on: Boolean,
    ): ConferenceDeviceFailure?

    /** V1.9.138 -- ends the floor microphone for good (the track is unpublished). Idempotent; never throws. */
    suspend fun endFloorMicrophone()

    suspend fun disconnect()
}

/**
 * V1.9.138 -- proof that the server gave THIS client the floor: it exists only as the result of a server packet that says "you"
 * ([issue], called from `EncounterFloor.kt` and nowhere else -- `ClientEncounterPrivacyTripwireTest` pins that). The constructor is
 * private, so no other code can invent one; [remainingSeconds] is what the packet said when it arrived.
 */
internal class FloorGrant private constructor(
    val remainingSeconds: Int,
) {
    internal companion object {
        fun issue(signal: EncounterFloorSignal.You): FloorGrant = FloorGrant(signal.remainingSeconds)
    }
}

/** An office holder's session: the listener plus the two media switches. Never handed to a congregation member. */
internal interface EncounterSpeakerSession : EncounterListenerSession {
    suspend fun setCamera(enabled: Boolean): ConferenceDeviceFailure?

    suspend fun setMicrophone(enabled: Boolean): ConferenceDeviceFailure?

    /**
     * V1.9.91: the input devices ([ConferenceDeviceKind.MICROPHONE], [ConferenceDeviceKind.CAMERA]) the browser shows; empty for
     * [ConferenceDeviceKind.SPEAKER] (the speaker is the `<audio>` elements' business, see `EncounterAudioOutput`), and empty while no room exists.
     */
    suspend fun listDevices(kind: ConferenceDeviceKind): List<ConferenceDeviceOption>

    /** V1.9.91: switches the active input device; `null` = switched. A refusal for the speaker. */
    suspend fun switchDevice(
        kind: ConferenceDeviceKind,
        id: String,
    ): ConferenceDeviceFailure?

    /** V1.9.91: the id of the active input device, `null` if none is known. */
    fun activeDeviceId(kind: ConferenceDeviceKind): String?

    /**
     * V1.9.114: the filter chain of the own microphone for the optional noise suppression, `null` while no microphone track exists. It puts a
     * processor in front of the SAME track (no unpublish, no mute change) and never opens a device itself.
     */
    fun noiseSuppressionChain(): NoiseSuppressionChain? = null
}

/**
 * What the room view wants to hear from the session. Everything arrives with the SDK-verified identity; [onChat] carries the
 * overwritten sender fields of `LiveKitRoomSession`'s chat trust boundary.
 */
internal class EncounterSessionCallbacks(
    val onRemoteTrack: (identity: String, displayName: String, track: Track, publication: TrackPublication) -> Unit,
    val onRemoteTrackGone: (identity: String, track: Track, publication: TrackPublication) -> Unit,
    val onParticipantJoined: (identity: String, displayName: String) -> Unit,
    val onParticipantLeft: (identity: String) -> Unit,
    val onLocalVideoTrack: (Track?) -> Unit,
    val onLocalTrackMuteChanged: (source: String, muted: Boolean) -> Unit,
    val onChat: (identity: String, displayName: String, text: String) -> Unit,
    val onReaction: (identity: String, reaction: EncounterReaction) -> Unit,
    val onAudioPlaybackChanged: (canPlay: Boolean) -> Unit,
    val onReconnecting: () -> Unit,
    val onReconnected: () -> Unit,
    val onDisconnected: (DisconnectCause) -> Unit,
    /** V1.9.79: a content-free "reload the seat list" packet; the identity is the SDK-verified sender. */
    val onSeatNudge: (identity: String) -> Unit = {},
    /** V1.9.79: the identities LiveKit currently reports as speaking (the room only looks at office holders' tiles). Volatile, never stored. */
    val onActiveSpeakers: (identities: List<String>) -> Unit = {},
    /** V1.9.95: the server sent the blessing (a packet without a participant). No data, no sender. */
    val onBlessing: () -> Unit = {},
    /** V1.9.96: the server sent the bell (a packet without a participant). No data, no sender. */
    val onBell: () -> Unit = {},
    /** V1.9.114: the own microphone track was (re-)published; the remembered noise suppression is applied again (idempotent). */
    val onMicTrackPublished: () -> Unit = {},
    /** V1.9.138: the server's floor signal (a packet without a participant, strictly parsed). It carries no name. */
    val onFloor: (EncounterFloorSignal) -> Unit = {},
    /** V1.9.166: a grid map packet (never from a participant, strictly parsed). It carries ids and coordinates, no name. */
    val onMap: (EncounterMapPacket) -> Unit = {},
    /** V1.9.362: the proximity-audio state packet (never from a participant, strictly parsed). No person, no position. */
    val onProximity: (EncounterProximityStateDto) -> Unit = {},
    /** V1.9.143: the server's recording signal (a packet without a participant, strictly parsed): "the pulpit is recorded", "the pulpit is asked". No name. */
    val onRecording: (EncounterRecordingSignal) -> Unit = {},
    /** V1.9.138: whether the OWN permission lets this connection publish a microphone (fires after connect and on every change). */
    val onMicrophonePermission: (allowed: Boolean) -> Unit = {},
)

/** The factory seam of the room view (a `jsTest` hands over a fake). The real one is [openEncounterSession]. */
internal typealias EncounterSessionOpener = (entry: EncounterEntryDto, callbacks: EncounterSessionCallbacks) -> EncounterListenerSession

private fun defaultLiveKitFactory(
    callbacks: EncounterSessionCallbacks,
    publishEnabled: Boolean,
): LiveKitRoomSession =
    LiveKitRoomSession(
        onRemoteTrack = callbacks.onRemoteTrack,
        onRemoteTrackGone = callbacks.onRemoteTrackGone,
        onParticipantJoined = callbacks.onParticipantJoined,
        onParticipantLeft = callbacks.onParticipantLeft,
        onLocalVideoTrack = callbacks.onLocalVideoTrack,
        onLocalTrackMuteChanged = callbacks.onLocalTrackMuteChanged,
        onRecordingStatusChanged = {},
        onActiveSpeakersChanged = callbacks.onActiveSpeakers,
        onActiveDeviceChanged = { _, _ -> },
        onMediaDevicesChanged = {},
        onMediaDevicesError = { _, _ -> },
        onChat = { message -> callbacks.onChat(message.senderMemberId, message.senderDisplayName, message.text) },
        onWhiteboardPreview = { _, _, _ -> },
        onWhiteboardCommit = { _, _, _ -> },
        onNotesCommit = { _, _, _ -> },
        onReconnecting = callbacks.onReconnecting,
        onReconnected = callbacks.onReconnected,
        onDisconnected = callbacks.onDisconnected,
        publishEnabled = publishEnabled,
        onEncounterReaction = callbacks.onReaction,
        onAudioPlaybackChanged = callbacks.onAudioPlaybackChanged,
        onEncounterSeatNudge = callbacks.onSeatNudge,
        onEncounterBlessing = callbacks.onBlessing,
        onEncounterBell = callbacks.onBell,
        onLocalMicrophoneTrackPublished = callbacks.onMicTrackPublished,
        onEncounterFloor = callbacks.onFloor,
        onEncounterMap = callbacks.onMap,
        onEncounterProximity = callbacks.onProximity,
        onEncounterRecording = callbacks.onRecording,
        onLocalMicrophonePermission = callbacks.onMicrophonePermission,
    )

/**
 * Builds the session of [entry]: an [EncounterSpeakerSession] ONLY when `entry.canPublish`, otherwise a plain [EncounterListenerSession].
 * [liveKitFactory] is the test seam for the underlying session; it receives the `publishEnabled` flag the production code derives from
 * the entry.
 */
internal fun openEncounterSession(
    entry: EncounterEntryDto,
    callbacks: EncounterSessionCallbacks,
    liveKitFactory: (EncounterSessionCallbacks, Boolean) -> LiveKitRoomSession = ::defaultLiveKitFactory,
): EncounterListenerSession {
    val liveKit = liveKitFactory(callbacks, entry.canPublish)
    return if (entry.canPublish) {
        SpeakerSession(liveKit = liveKit, entry = entry)
    } else {
        ListenerSession(liveKit = liveKit, entry = entry)
    }
}

private open class ListenerSession(
    protected val liveKit: LiveKitRoomSession,
    private val entry: EncounterEntryDto,
) : EncounterListenerSession {
    override suspend fun connect(): ConferenceConnectFailure? =
        liveKit.connect(entry.join.serverUrl, entry.join.token, entry.join.turnServers)

    override suspend fun sendReaction(reaction: EncounterReaction): Boolean {
        if (!entry.canPublishData) return false
        liveKit.sendEncounterReaction(reaction)
        return true
    }

    override suspend fun sendChat(text: String): Boolean {
        if (!entry.canPublishData) return false
        // The wire DTO has a time field the room never shows; it is sent as 0 so the chat leaves no time trail.
        liveKit.sendChat(
            ConferenceChatMessage(
                senderMemberId = entry.join.identity,
                senderDisplayName = entry.join.displayName,
                text = text,
                sentAtEpochMs = 0L,
            ),
        )
        return true
    }

    override suspend fun sendSeatNudge(): Boolean {
        if (!entry.canPublishData) return false
        liveKit.sendEncounterSeatNudge()
        return true
    }

    override suspend fun startAudio() = liveKit.startAudio()

    /** The only media path of a listener; it opens only for a [FloorGrant] that still has time. */
    override suspend fun floorMicrophone(
        grant: FloorGrant,
        on: Boolean,
    ): ConferenceDeviceFailure? {
        if (!on) {
            liveKit.closeFloorMicrophone()
            return null
        }
        if (grant.remainingSeconds <= 0) return ConferenceDeviceFailure.OTHER
        liveKit.openFloorMicrophone()
        return liveKit.setFloorMicrophone(true)
    }

    override suspend fun endFloorMicrophone() = liveKit.closeFloorMicrophone()

    override suspend fun disconnect() = liveKit.disconnect()
}

private class SpeakerSession(
    liveKit: LiveKitRoomSession,
    entry: EncounterEntryDto,
) : ListenerSession(liveKit, entry),
    EncounterSpeakerSession {
    override suspend fun setCamera(enabled: Boolean): ConferenceDeviceFailure? = liveKit.setCamera(enabled)

    override suspend fun setMicrophone(enabled: Boolean): ConferenceDeviceFailure? = liveKit.setMicrophone(enabled)

    // `runCatching`, NOT `guarded {}`: `switchDevice` answers success with `null`, which `guarded {}` also yields for a thrown exception;
    // and the underlying calls throw while no room exists.
    override suspend fun listDevices(kind: ConferenceDeviceKind): List<ConferenceDeviceOption> =
        if (kind == ConferenceDeviceKind.SPEAKER) emptyList() else runCatching { liveKit.listDevices(kind) }.getOrDefault(emptyList())

    override suspend fun switchDevice(
        kind: ConferenceDeviceKind,
        id: String,
    ): ConferenceDeviceFailure? =
        if (kind == ConferenceDeviceKind.SPEAKER) {
            ConferenceDeviceFailure.OTHER
        } else {
            runCatching { liveKit.switchDevice(kind, id) }.getOrElse { ConferenceDeviceFailure.OTHER }
        }

    override fun activeDeviceId(kind: ConferenceDeviceKind): String? =
        if (kind == ConferenceDeviceKind.SPEAKER) null else runCatching { liveKit.activeDeviceId(kind) }.getOrNull()

    override fun noiseSuppressionChain(): NoiseSuppressionChain? = liveKit.noiseSuppressionChain()

    /** An office holder has a microphone of their own and never uses the floor of the congregation: nothing happens here. */
    override suspend fun floorMicrophone(
        grant: FloorGrant,
        on: Boolean,
    ): ConferenceDeviceFailure? = ConferenceDeviceFailure.OTHER

    override suspend fun endFloorMicrophone() = Unit
}

// ── V1.9.80 Stage 2b: the audio session of a TABLE ─────────────────────────────────────────────────────────────────────

/**
 * V1.9.80 -- the second, separate LiveKit session of a person who sits at a table: audio only. The type has NO camera, NO screen share
 * and NO data method (the narrowest possible interface); the server's table token additionally grants only the microphone source
 * (`canPublishSources = ["microphone"]`) and no data channel. The microphone is OFF after [connect]; [microphone] is the only media call
 * and it needs a token with `canPublish = true` (a quieted table's token has none, and the runtime flag `publishEnabled` refuses the
 * call too).
 */
internal interface EncounterTableSession {
    /** Connects to the table's room. `null` = connected, otherwise why not. Publishes nothing. */
    suspend fun connect(): ConferenceConnectFailure?

    /** Switches the own microphone; a typed refusal when the token may not publish. */
    suspend fun microphone(on: Boolean): ConferenceDeviceFailure?

    /** Leaves the table room and stops the local audio track. */
    suspend fun disconnect()
}

/**
 * V1.9.91 -- the table session's microphone devices, a SEPARATE narrow interface (the three-member [EncounterTableSession] stays as it
 * is, pinned by `ClientEncounterPrivacyTripwireTest`): list, switch and read the microphone of the table room, nothing else -- no
 * camera, no speaker (the speaker is the room's `<audio>` elements), no data. [TableAudioSession] implements both.
 */
internal interface EncounterTableMicrophoneDevices {
    /** The microphones the browser shows; empty while the table is quieted (the session may not publish) or not connected. */
    suspend fun listMicrophones(): List<ConferenceDeviceOption>

    /** Switches the active microphone; `null` = switched. */
    suspend fun switchMicrophone(id: String): ConferenceDeviceFailure?

    /** The id of the active microphone, `null` if none is known. */
    fun activeMicrophoneId(): String?
}

/**
 * V1.9.365 -- the table session's voluntary video bubble, a SEPARATE narrow interface (the three-member [EncounterTableSession] stays as it is,
 * pinned by `ClientEncounterPrivacyTripwireTest`): exactly one member. `true` starts the own bubble (the browser asks for the camera now), `false`
 * stops it for good (the camera light goes out). A typed refusal (`null` = done) when the token carries no `camera`. [TableAudioSession] implements it.
 */
internal interface EncounterTableCamera {
    suspend fun camera(on: Boolean): TableCameraFailure?
}

/**
 * What the table view wants to hear: audio tracks, the CAMERA videos of the people at the same table (V1.9.365; a screen share or any other video
 * source is dropped unread), the own bubble, the speakers, and the end of the connection.
 */
internal class EncounterTableCallbacks(
    val onAudioTrack: (identity: String, track: Track) -> Unit,
    val onAudioTrackGone: (identity: String, track: Track) -> Unit,
    /** V1.9.365: a CAMERA video track of a person at this table. Never a screen share. */
    val onVideoTrack: (identity: String, track: Track) -> Unit = { _, _ -> },
    val onVideoTrackGone: (identity: String, track: Track) -> Unit = { _, _ -> },
    /** V1.9.365: the own bubble (a local video track) started (non-null) or ended (`null`). */
    val onLocalVideo: (Track?) -> Unit = {},
    /** V1.9.365: the SERVER muted the own camera track (a picture that is too large); the others see nothing, so the view must say so. */
    val onLocalCameraMuted: () -> Unit = {},
    val onActiveSpeakers: (identities: List<String>) -> Unit,
    val onDisconnected: (DisconnectCause) -> Unit,
    val onReconnecting: () -> Unit = {},
    val onReconnected: () -> Unit = {},
)

/** The factory seam of the table view (a `jsTest` hands over a fake). The real one is [openEncounterTableSession]. */
internal typealias EncounterTableSessionOpener = (
    token: EncounterTableTokenDto,
    callbacks: EncounterTableCallbacks,
) -> EncounterTableSession

private fun tableLiveKitSession(
    callbacks: EncounterTableCallbacks,
    publishEnabled: Boolean,
    roomFactory: (RoomOptions) -> Room,
): LiveKitRoomSession =
    LiveKitRoomSession(
        // Audio, and VIDEO only from the camera source (V1.9.365). A screen share or any other source is dropped unread (the server reconciler
        // rotates a table that carries one anyway).
        onRemoteTrack = { identity, _, track, publication ->
            if (track.kind == "audio") {
                callbacks.onAudioTrack(identity, track)
            } else if (track.kind == "video" && publication.source == "camera") {
                callbacks.onVideoTrack(identity, track)
            }
        },
        onRemoteTrackGone = { identity, track, publication ->
            if (track.kind == "audio") {
                callbacks.onAudioTrackGone(identity, track)
            } else if (track.kind == "video" && publication.source == "camera") {
                callbacks.onVideoTrackGone(identity, track)
            }
        },
        onParticipantJoined = { _, _ -> },
        onParticipantLeft = { _ -> },
        onLocalVideoTrack = callbacks.onLocalVideo,
        onLocalTrackMuteChanged = { source, muted -> if (muted && source == "camera") callbacks.onLocalCameraMuted() },
        onRecordingStatusChanged = {},
        onActiveSpeakersChanged = callbacks.onActiveSpeakers,
        onActiveDeviceChanged = { _, _ -> },
        onMediaDevicesChanged = {},
        onMediaDevicesError = { _, _ -> },
        onChat = { _ -> },
        onWhiteboardPreview = { _, _, _ -> },
        onWhiteboardCommit = { _, _, _ -> },
        onNotesCommit = { _, _, _ -> },
        onReconnecting = callbacks.onReconnecting,
        onReconnected = callbacks.onReconnected,
        onDisconnected = callbacks.onDisconnected,
        roomFactory = roomFactory,
        publishEnabled = publishEnabled,
    )

/**
 * Builds the audio session of [token]; the underlying session gets `publishEnabled = token.canPublish` (a quieted table's token has none).
 * [roomFactory] is the test seam for the LiveKit room (a fake room in a `jsTest`).
 */
internal fun openEncounterTableSession(
    token: EncounterTableTokenDto,
    callbacks: EncounterTableCallbacks,
    roomFactory: (RoomOptions) -> Room = { options -> Room(options) },
): EncounterTableSession =
    TableAudioSession(
        liveKit = tableLiveKitSession(callbacks = callbacks, publishEnabled = token.canPublish, roomFactory = roomFactory),
        token = token,
    )

private class TableAudioSession(
    private val liveKit: LiveKitRoomSession,
    private val token: EncounterTableTokenDto,
) : EncounterTableSession,
    EncounterTableMicrophoneDevices,
    EncounterTableCamera {
    override suspend fun connect(): ConferenceConnectFailure? =
        liveKit.connect(token.join.serverUrl, token.join.token, token.join.turnServers)

    override suspend fun microphone(on: Boolean): ConferenceDeviceFailure? = liveKit.setMicrophone(on)

    override suspend fun camera(on: Boolean): TableCameraFailure? {
        // The server grants the camera with the token (`canPublishCamera`); without it nothing is asked of the browser at all.
        if (on && !token.canPublishCamera) return TableCameraFailure.OTHER
        return liveKit.setTableCamera(on)
    }

    override suspend fun disconnect() {
        // The camera always ends first (the light goes out) -- also when the table is left.
        runCatching { liveKit.setTableCamera(false) }
        liveKit.disconnect()
    }

    override suspend fun listMicrophones(): List<ConferenceDeviceOption> =
        runCatching { liveKit.listDevices(ConferenceDeviceKind.MICROPHONE) }.getOrDefault(emptyList())

    override suspend fun switchMicrophone(id: String): ConferenceDeviceFailure? =
        runCatching { liveKit.switchDevice(ConferenceDeviceKind.MICROPHONE, id) }.getOrElse { ConferenceDeviceFailure.OTHER }

    override fun activeMicrophoneId(): String? = runCatching { liveKit.activeDeviceId(ConferenceDeviceKind.MICROPHONE) }.getOrNull()
}
