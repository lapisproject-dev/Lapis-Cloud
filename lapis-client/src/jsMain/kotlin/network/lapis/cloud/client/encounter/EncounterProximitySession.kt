package network.lapis.cloud.client.encounter

import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import network.lapis.cloud.client.livekit.Room
import network.lapis.cloud.client.livekit.RoomConnectOptions
import network.lapis.cloud.client.livekit.RoomEvent
import network.lapis.cloud.client.livekit.RoomOptions
import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.rpc.IEncounterSpaceService

/** What the controls and the map show; ids only, never a name. */
internal class EncounterProximityUiState(
    /** The function is on in this session (server packet or RPC answer). */
    val on: Boolean,
    /** The person stands on the map and is connected to the proximity room. */
    val connected: Boolean,
    /** The own microphone for the proximity room is open. */
    val micOpen: Boolean,
    val mono: Boolean,
    /** The automatic reconnect attempts are used up: the controls offer "Erneut verbinden". */
    val gaveUp: Boolean,
    /** The browser blocks the audio context: the controls offer "Ton aktivieren". */
    val audioBlocked: Boolean,
    /** Identities whose proximity microphone is open (ids only). */
    val openMics: Set<String>,
)

/**
 * V1.9.362 -- the browser side of "Hoeren in der Naehe": a SECOND LiveKit room (never shared with the main room or a table, so a failure here
 * stays here), joined with `autoSubscribe = false`. The server alone decides what is heard (`UpdateSubscriptions`); this class only plays what
 * arrives, at the loudness and balance that follow from the positions ([EncounterProximityAudio]).
 *
 * - **Always closed first**: every new activation (new epoch) tears the connection down and starts with the microphone CLOSED; the microphone is
 *   never reopened by itself (not after a reconnect, not after the function was switched off and on).
 * - **Reconnect**: 2, 5, 10 and 30 seconds, then the person decides ([reconnect]). The error text is never read.
 * - **Nothing is stored** (no browser storage, no server write of a position); the audio graph dies with [dispose].
 */
internal class EncounterProximitySession(
    private val spaceId: String,
    private val selfId: String,
    private val rpc: IEncounterSpaceService,
    private val scope: CoroutineScope,
    private val audio: EncounterProximityAudio = EncounterProximityAudio(),
    private val roomFactory: (RoomOptions) -> Room = { options -> Room(options) },
    private val schedule: (delayMs: Long, action: () -> Unit) -> () -> Unit = ::browserSchedule,
    private val onChange: (EncounterProximityUiState) -> Unit = {},
    /** The own proximity microphone was opened: the room mutes a floor microphone of the main room (and never reopens it). */
    private val onMicOpened: () -> Unit = {},
) {
    private var on = false
    private var epoch: String? = null
    private var room: Room? = null
    private var connecting: Job? = null
    private var attempt = 0
    private var cancelRetry: (() -> Unit)? = null
    private var micOpen = false
    private var mono = false
    private var gaveUp = false
    private var selfOnMap = false
    private var disposed = false
    private var people: Map<String, EncounterMapPositionDto> = emptyMap()
    private var openMics: Set<String> = emptySet()

    val state: EncounterProximityUiState
        get() =
            EncounterProximityUiState(
                on = on,
                connected = room != null,
                micOpen = micOpen,
                mono = mono,
                gaveUp = gaveUp,
                audioBlocked = audio.suspended,
                openMics = openMics,
            )

    /** The state of the function (server packet or RPC answer). A new epoch is a new room: everything starts closed. */
    fun applyState(dto: EncounterProximityStateDto) {
        if (disposed) return
        if (!dto.active) {
            on = false
            epoch = dto.epoch
            teardown()
            publish()
            return
        }
        if (on && epoch == dto.epoch) return
        teardown()
        on = true
        epoch = dto.epoch
        attempt = 0
        gaveUp = false
        connectIfPossible()
        publish()
    }

    /** The positions changed (the map controller's model): moves gain and balance, joins or leaves the room with the map. */
    fun onPositions(
        positions: List<EncounterMapPositionDto>,
        onMap: Boolean,
    ) {
        if (disposed) return
        people = positions.associateBy { it.memberId }
        val wasOnMap = selfOnMap
        selfOnMap = onMap
        if (!onMap) {
            if (wasOnMap) {
                // Off the map = out of the room, microphone closed (the server removes a person who is not a walker anyway).
                audio.silenceAll()
                teardown()
                publish()
            }
            return
        }
        if (on && room == null && connecting == null && cancelRetry == null && !gaveUp) connectIfPossible()
        applyAudio()
    }

    /** "Mikrofon fuer die Naehe": opens or closes the own microphone. Runs in a click, so it also resumes a blocked audio context. */
    fun toggleMicrophone(open: Boolean) {
        if (disposed) return
        audio.resume()
        val current = room
        if (current == null) {
            micOpen = false
            publish()
            return
        }
        scope.launch {
            val ok =
                try {
                    current.localParticipant.setMicrophoneEnabled(open).await()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            if (room !== current) return@launch
            micOpen = ok && open
            if (micOpen) onMicOpened()
            publish()
        }
    }

    /** "Mono": the balance off, a local choice that lives in this object only. */
    fun setMono(value: Boolean) {
        mono = value
        applyAudio()
        publish()
    }

    /** "Ton aktivieren": resumes the audio context (a user gesture). */
    fun resumeAudio() {
        audio.resume()
        publish()
    }

    /** "Erneut verbinden" after the automatic attempts. */
    fun reconnect() {
        if (disposed || !on) return
        attempt = 0
        gaveUp = false
        teardown()
        connectIfPossible()
        publish()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        teardown()
        audio.dispose()
    }

    // ── internals ─────────────────────────────────────────────────────────

    private fun connectIfPossible() {
        if (disposed || !on || !selfOnMap || room != null || connecting != null) return
        lateinit var thisJob: Job
        var created: Room? = null
        thisJob =
            scope.launch {
                try {
                    val token = rpc.proximityToken(spaceId)
                    if (!on || disposed) return@launch
                    val fresh = roomFactory(js("{}").unsafeCast<RoomOptions>())
                    created = fresh
                    wire(fresh)
                    val options = js("{}").unsafeCast<RoomConnectOptions>()
                    options.autoSubscribe = false
                    fresh.connect(token.url, token.token, options).await()
                    if (!on || disposed || !selfOnMap || connecting !== thisJob) {
                        fresh.disconnect()
                        return@launch
                    }
                    room = fresh
                    attempt = 0
                    micOpen = false
                    refreshMics()
                    applyAudio()
                } catch (e: CancellationException) {
                    // A cancelled connect must not leave a wired, possibly connected room behind (it is not yet in `room`).
                    created?.let { runCatching { it.disconnect() } }
                    throw e
                } catch (_: Throwable) {
                    // the error text is never read; the person is told in fixed words by the controls
                    if (connecting === thisJob) {
                        room = null
                        scheduleRetry()
                    }
                } finally {
                    // Only the job that is still current clears the reference: a cancelled job resumes late and must not wipe its successor.
                    if (connecting === thisJob) {
                        connecting = null
                        publish()
                    }
                }
            }
        connecting = thisJob
    }

    private fun wire(created: Room) {
        created.on(RoomEvent.TrackSubscribed) { p0, _, p2, _ ->
            val participant = p2.unsafeCast<dynamic>()
            val identity = participant.identity as? String ?: return@on
            audio.attach(identity, p0.asDynamic().mediaStreamTrack)
            applyAudio()
            publish()
        }
        created.on(RoomEvent.TrackUnsubscribed) { _, _, p2, _ ->
            val identity = p2.asDynamic().identity as? String ?: return@on
            audio.detach(identity)
            publish()
        }
        for (event in listOf(
            RoomEvent.TrackMuted,
            RoomEvent.TrackUnmuted,
            "trackPublished",
            "trackUnpublished",
            RoomEvent.ParticipantConnected,
        )) {
            created.on(event) { _, _, _, _ ->
                refreshMics()
                publish()
            }
        }
        created.on(RoomEvent.ParticipantDisconnected) { p0, _, _, _ ->
            (p0.asDynamic().identity as? String)?.let { audio.detach(it) }
            refreshMics()
            publish()
        }
        created.on(RoomEvent.Disconnected) { _, _, _, _ ->
            if (room === created) {
                room = null
                micOpen = false
                openMics = emptySet()
                audio.silenceAll()
                if (on && selfOnMap) scheduleRetry()
                publish()
            }
        }
    }

    private fun refreshMics() {
        val current =
            room ?: run {
                openMics = emptySet()
                return
            }
        val found = HashSet<String>()
        current.remoteParticipants.forEach { participant: dynamic, _: dynamic ->
            val identity = participant.identity as? String ?: return@forEach
            participant.trackPublications.forEach { publication: dynamic, _: dynamic ->
                if (publication.source == "microphone" && publication.isMuted == false) found += identity
            }
        }
        openMics = found
    }

    private fun applyAudio() {
        val me = people[selfId] ?: return
        for ((identity, other) in people) {
            if (identity == selfId) continue
            audio.update(identity, encounterProximitySettingFor(self = me, other = other, mono = mono))
        }
    }

    private fun scheduleRetry() {
        cancelRetry?.invoke()
        cancelRetry = null
        val delay = encounterProximityReconnectDelay(attempt)
        if (delay == null) {
            gaveUp = true
            return
        }
        attempt++
        cancelRetry =
            schedule(delay) {
                cancelRetry = null
                connectIfPossible()
            }
    }

    private fun teardown() {
        cancelRetry?.invoke()
        cancelRetry = null
        connecting?.cancel()
        connecting = null
        val current = room
        room = null
        micOpen = false
        openMics = emptySet()
        current?.let { runCatching { it.disconnect() } }
        audio.detachAll()
    }

    private fun publish() {
        if (!disposed) onChange(state)
    }
}

private fun browserSchedule(
    delayMs: Long,
    action: () -> Unit,
): () -> Unit {
    val handle = window.setTimeout({ action() }, delayMs.toInt())
    return { window.clearTimeout(handle) }
}
