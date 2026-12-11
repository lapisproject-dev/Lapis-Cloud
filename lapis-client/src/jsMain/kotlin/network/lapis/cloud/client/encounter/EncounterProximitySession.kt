package network.lapis.cloud.client.encounter

import kotlinx.browser.document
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
import network.lapis.cloud.shared.rpc.ForbiddenException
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
 *
 * V1.9.363: the room is left at once (microphone closed, fail closed) but the sound fades out softly; a refused token is checked against
 * `proximityState` (after a server restart the function is off: no "Erneut verbinden"); a vanished source loses its gain; a device change that
 * ends the microphone closes it (never reopens it); a tab that becomes visible tries to resume the audio. All listeners die with [dispose].
 */
internal class EncounterProximitySession(
    private val spaceId: String,
    private val selfId: String,
    private val rpc: IEncounterSpaceService,
    private val scope: CoroutineScope,
    /** Builds the audio graph; the callback MUST be wired to the context's `statechange` (blocked / interrupted / running), so the controls re-render. */
    audioFactory: (onStateChange: () -> Unit) -> EncounterProximityAudio = { onState -> EncounterProximityAudio(onStateChange = onState) },
    private val roomFactory: (RoomOptions) -> Room = { options -> Room(options) },
    private val schedule: (delayMs: Long, action: () -> Unit) -> () -> Unit = ::browserSchedule,
    private val onChange: (EncounterProximityUiState) -> Unit = {},
    /** The own proximity microphone was opened: the room mutes a floor microphone of the main room (and never reopens it). */
    private val onMicOpened: () -> Unit = {},
    private val environment: EncounterProximityEnvironment = browserProximityEnvironment,
) {
    private val audio: EncounterProximityAudio = audioFactory { publish() }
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
    private val removeListeners: List<() -> Unit> =
        listOf(
            environment.onDeviceChange { onDeviceChange() },
            environment.onVisible { onVisible() },
        )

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
        if (isStale(dto)) return
        if (!dto.active) {
            on = false
            epoch = dto.epoch
            leaveRoomAndFade()
            publish()
            return
        }
        if (on && epoch == dto.epoch) return
        leaveRoomAndFade()
        on = true
        epoch = dto.epoch
        attempt = 0
        gaveUp = false
        connectIfPossible()
        publish()
    }

    /**
     * V1.9.366: the server stamps every state with a monotonic generation; a state with a LOWER generation than one already seen is an overtaken
     * packet (an "off" arriving after the next "on") and is ignored. Generation 0 = an old server, always applied.
     */
    private var lastGeneration: Long = 0

    private fun isStale(dto: EncounterProximityStateDto): Boolean {
        if (dto.generation <= 0) return false
        if (dto.generation < lastGeneration) return true
        lastGeneration = dto.generation
        return false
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
                leaveRoomAndFade()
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
            if (room !== current) {
                // The room was left while the browser asked for the microphone (permission dialog): fail closed, the leaving room must not keep
                // a published microphone until its fade ends.
                if (ok && open) closeMicrophoneQuietly(current)
                return@launch
            }
            micOpen = ok && open
            if (micOpen) onMicOpened()
            publish()
        }
    }

    private suspend fun closeMicrophoneQuietly(current: Room) {
        try {
            current.localParticipant.setMicrophoneEnabled(false).await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // the disconnect at the end of the fade closes it all the same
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

    /** A click that opens the map: the audio context may be created and resumed now (a user gesture), never earlier. */
    fun primeAudio() {
        if (disposed) return
        audio.primeFromGesture()
        publish()
    }

    /** "Erneut verbinden" after the automatic attempts. */
    fun reconnect() {
        if (disposed || !on) return
        attempt = 0
        gaveUp = false
        audio.primeFromGesture()
        leaveRoomAndFade()
        connectIfPossible()
        publish()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        removeListeners.forEach { runCatching { it() } }
        teardownRoom()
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
                    val token =
                        try {
                            rpc.proximityToken(spaceId)
                        } catch (e: ForbiddenException) {
                            // Refused: the function may be off (a server restart forgets it). Ask once; off or a new epoch ends this attempt.
                            if (resolveRefusal()) return@launch
                            throw e
                        }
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
                    attachAlreadySubscribed(fresh)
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

    // Rooms that are already left but kept connected for the fade-out (disconnected when it ends, or at dispose).
    private val leaving = HashSet<Room>()

    private fun wire(created: Room) {
        // Only the current room may touch the nodes: a left room (kept for the fade, also while and after its disconnect) or an unfinished/cancelled connect must not.
        created.on(RoomEvent.TrackSubscribed) { p0, _, p2, _ ->
            if (room !== created) return@on
            val participant = p2.unsafeCast<dynamic>()
            val identity = participant.identity as? String ?: return@on
            audio.attach(identity, p0.unsafeCast<dynamic>().mediaStreamTrack)
            applyAudio()
            publish()
        }
        created.on(RoomEvent.TrackUnsubscribed) { _, _, p2, _ ->
            if (room !== created) return@on
            val identity = p2.unsafeCast<dynamic>().identity as? String ?: return@on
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
                if (room !== created) return@on
                refreshMics()
                publish()
            }
        }
        created.on(RoomEvent.ParticipantDisconnected) { p0, _, _, _ ->
            if (room !== created) return@on
            (p0.unsafeCast<dynamic>().identity as? String)?.let { audio.detach(it) }
            refreshMics()
            publish()
        }
        created.on(RoomEvent.Disconnected) { _, _, _, _ ->
            if (room === created) {
                room = null
                micOpen = false
                openMics = emptySet()
                audio.fadeOutAll()
                if (on && selfOnMap) scheduleRetry()
                publish()
            }
        }
    }

    // Tracks that arrived between the connect and `room = fresh` were dropped by the `room !== created` guard: pick up what is already subscribed.
    private fun attachAlreadySubscribed(fresh: Room) {
        fresh.remoteParticipants.forEach { participant: dynamic, _: dynamic ->
            val identity = participant.identity as? String ?: return@forEach
            participant.trackPublications.forEach { publication: dynamic, _: dynamic ->
                val track = publication.track
                if (publication.kind == "audio" && publication.isSubscribed == true && track != null && track.mediaStreamTrack != null) {
                    audio.attach(identity, track.mediaStreamTrack)
                }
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
        // A source that is attached but left the map keeps no old loudness: silent until the server unsubscribes it.
        for (key in audio.keys()) {
            if (key != selfId && key !in people) audio.update(key, EncounterProximitySetting(gain = 0.0, balance = 0.0))
        }
    }

    /** `true` if `proximityState` showed that this attempt is over (the function is off, or a newer epoch took over). */
    private suspend fun resolveRefusal(): Boolean {
        val dto =
            try {
                rpc.proximityState(spaceId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return false
            }
        if (dto.generation in 1 until lastGeneration) return false
        if (!dto.active || dto.epoch != epoch) {
            applyState(dto)
            return true
        }
        return false
    }

    /** A device was plugged or removed: a proximity microphone whose track ended (or is muted by the system) is closed -- and never reopened. */
    private fun onDeviceChange() {
        val current = room ?: return
        if (disposed || !micOpen || !localMicrophoneGone(current)) return
        micOpen = false
        publish()
        scope.launch {
            try {
                current.localParticipant.setMicrophoneEnabled(false).await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // the track is gone anyway
            }
        }
    }

    /** The tab came back to the front: one attempt to resume a blocked audio context (it may need a click; then the controls say so). */
    private fun onVisible() {
        if (disposed) return
        audio.resumeIfPossible()
        publish()
    }

    private fun localMicrophoneGone(current: Room): Boolean =
        try {
            val publication = current.localParticipant.asDynamic().getTrackPublication("microphone")
            val track = publication?.track?.mediaStreamTrack
            publication == null || track == null || track.readyState == "ended" || publication.isMuted == true
        } catch (_: Throwable) {
            false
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

    /**
     * Leaves the room: the microphone is closed at once (fail closed), the room stays connected only while the sound fades out (a disconnect ends
     * the remote tracks immediately, so the fade needs the connection), then it is disconnected.
     */
    private fun leaveRoomAndFade() {
        val wasOpen = micOpen
        val current = detachRoomState()
        if (current == null) {
            audio.fadeOutAll()
            return
        }
        leaving += current
        if (wasOpen) {
            scope.launch {
                try {
                    current.localParticipant.setMicrophoneEnabled(false).await()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // the disconnect at the end of the fade closes it all the same
                }
            }
        }
        audio.fadeOutAll {
            if (leaving.remove(current)) runCatching { current.disconnect() }
        }
    }

    private fun detachRoomState(): Room? {
        cancelRetry?.invoke()
        cancelRetry = null
        connecting?.cancel()
        connecting = null
        val current = room
        room = null
        micOpen = false
        openMics = emptySet()
        return current
    }

    private fun teardownRoom() {
        detachRoomState()?.let { runCatching { it.disconnect() } }
        leaving.toList().forEach { runCatching { it.disconnect() } }
        leaving.clear()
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

/** The two browser events the session reacts to; a seam so a test can fire them and count the listeners. Each registration returns its remover. */
internal interface EncounterProximityEnvironment {
    fun onDeviceChange(handler: () -> Unit): () -> Unit

    fun onVisible(handler: () -> Unit): () -> Unit
}

internal val browserProximityEnvironment =
    object : EncounterProximityEnvironment {
        override fun onDeviceChange(handler: () -> Unit): () -> Unit {
            val devices = window.navigator.asDynamic().mediaDevices
            if (devices == null || devices == undefined) return {}
            val listener: (dynamic) -> Unit = { _ -> handler() }
            devices.addEventListener("devicechange", listener)
            return { devices.removeEventListener("devicechange", listener) }
        }

        override fun onVisible(handler: () -> Unit): () -> Unit {
            val listener: (dynamic) -> Unit = { _ -> if ((document.asDynamic().visibilityState as? String) == "visible") handler() }
            document.addEventListener("visibilitychange", listener)
            return { document.removeEventListener("visibilitychange", listener) }
        }
    }
