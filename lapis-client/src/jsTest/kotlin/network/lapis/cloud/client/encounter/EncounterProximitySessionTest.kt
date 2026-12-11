package network.lapis.cloud.client.encounter

import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.promise
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.client.livekit.Room
import network.lapis.cloud.client.livekit.RoomEvent
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.EncounterProximityTokenDto
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import kotlin.js.Promise
import kotlin.js.unsafeCast
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * V1.9.362 -- the browser side of proximity audio against a fake LiveKit room and a fake scheduler: the connect race (a cancelled connect must not
 * clear its successor and must disconnect its room), the reconnect backoff 2/5/10/30 s then "gave up", and "the microphone is never reopened by
 * itself" across a new epoch.
 */
class EncounterProximitySessionTest {
    private enum class ConnectMode { IMMEDIATE, PENDING, REJECT }

    private class FakeRoom(
        var mode: ConnectMode,
    ) {
        val listeners = mutableMapOf<String, dynamic>()
        var disconnects = 0
        val subscribedIdentities = mutableListOf<String>()
        var microphoneCalls = 0
        var resolveConnect: (() -> Unit)? = null

        /** Identities that are already subscribed (audio, microphone source) when the connect ends. */
        var preSubscribed = listOf<String>()

        /** When set, `setMicrophoneEnabled` stays pending (the permission dialog) until [releaseMicrophone]. */
        var holdMicrophone = false
        val microphoneArgs = mutableListOf<Boolean>()
        private val heldMicrophone = mutableListOf<() -> Unit>()

        fun releaseMicrophone() {
            heldMicrophone.forEach { it() }
            heldMicrophone.clear()
        }

        /** What the local microphone publication reports (`device change` tests). */
        var micTrackState = "live"

        fun asRoom(): Room {
            val fake: dynamic = js("({})")
            val participants = preSubscribed.map { id -> remoteParticipant(id) }.toTypedArray()
            fake.remoteParticipants = js("({ forEach: function (cb) { participants.forEach(function (p) { cb(p, p.identity); }); } })")
            val local: dynamic = js("({})")
            local.setMicrophoneEnabled = { value: Boolean ->
                microphoneCalls++
                microphoneArgs += value
                if (holdMicrophone) {
                    Promise<Unit> { resolve, _ -> heldMicrophone += { resolve(Unit) } }
                } else {
                    Promise.resolve(null)
                }
            }
            local.getTrackPublication = { _: String ->
                val publication: dynamic = js("({ isMuted: false })")
                val track: dynamic = js("({ mediaStreamTrack: {} })")
                track.mediaStreamTrack.readyState = micTrackState
                publication.track = track
                publication
            }
            fake.localParticipant = local
            fake.connect = { _: String, _: String, _: dynamic ->
                Promise<Unit> { resolve, reject ->
                    when (mode) {
                        ConnectMode.IMMEDIATE -> resolve(Unit)
                        ConnectMode.REJECT -> reject(Throwable("simulated"))
                        ConnectMode.PENDING -> resolveConnect = { resolve(Unit) }
                    }
                }
            }
            fake.disconnect = { _: dynamic ->
                disconnects++
                // like livekit-client's handleDisconnect: every subscribed track ends with a TrackUnsubscribed event
                val l = listeners[RoomEvent.TrackUnsubscribed]
                if (l != null) {
                    subscribedIdentities.forEach { id ->
                        val participant: dynamic = js("({})")
                        participant.identity = id
                        l(null, null, participant, null)
                    }
                }
                Promise.resolve(Unit)
            }
            fake.on = { event: String, l: dynamic ->
                listeners[event] = l
                fake
            }
            return fake.unsafeCast<Room>()
        }

        private fun remoteParticipant(id: String): dynamic =
            js(
                "({ identity: id, trackPublications: { forEach: function (cb) { " +
                    "cb({ kind: 'audio', source: 'microphone', isSubscribed: true, isMuted: false, track: { mediaStreamTrack: {} } }, 'sid'); } } })",
            )

        fun emitDisconnected() {
            val l = listeners.getValue(RoomEvent.Disconnected)
            l(null, null, null, null)
        }
    }

    private class FakeProximityRpc(
        private val inner: IEncounterSpaceService = FakeMapService(),
    ) : IEncounterSpaceService by inner {
        var tokenCalls = 0
        var refuseToken = false
        var stateAnswer = EncounterProximityStateDto(active = true, epoch = "e1")
        var stateCalls = 0

        override suspend fun proximityState(spaceId: String): EncounterProximityStateDto {
            stateCalls++
            return stateAnswer
        }

        override suspend fun proximityToken(spaceId: String): EncounterProximityTokenDto {
            tokenCalls++
            if (refuseToken) throw ForbiddenException()
            return EncounterProximityTokenDto(url = "wss://x", token = "t", expiresAt = LocalDateTime(2099, 1, 1, 0, 0))
        }
    }

    private class FakeEnv : EncounterProximityEnvironment {
        val deviceHandlers = mutableListOf<() -> Unit>()
        val visibleHandlers = mutableListOf<() -> Unit>()
        var removed = 0

        override fun onDeviceChange(handler: () -> Unit): () -> Unit {
            deviceHandlers += handler
            return {
                deviceHandlers -= handler
                removed++
            }
        }

        override fun onVisible(handler: () -> Unit): () -> Unit {
            visibleHandlers += handler
            return {
                visibleHandlers -= handler
                removed++
            }
        }
    }

    private class Rig(
        mode: ConnectMode,
    ) {
        val world = FakeAudioWorld()
        val env = FakeEnv()
        val rooms = mutableListOf<FakeRoom>()
        var nextMode = mode
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val rpc = FakeProximityRpc()
        var micOpened = 0
        var lastState: EncounterProximityUiState? = null
        var preSubscribed = listOf<String>()
        var holdMicrophone = false

        val session =
            EncounterProximitySession(
                spaceId = "space",
                selfId = "me",
                rpc = rpc,
                scope = GlobalScope,
                audioFactory = { onState -> world.audio(onState) },
                environment = env,
                roomFactory = { _ ->
                    FakeRoom(nextMode)
                        .also {
                            it.preSubscribed = preSubscribed
                            it.holdMicrophone = holdMicrophone
                            rooms += it
                        }.asRoom()
                },
                schedule = { delayMs, action ->
                    scheduled += delayMs to action
                    ({ })
                },
                onChange = { lastState = it },
                onMicOpened = { micOpened++ },
            )

        fun fakeOf(index: Int) = rooms[index]

        fun standOnMap() = session.onPositions(listOf(EncounterMapPositionDto("me", 5, 5, EncounterMapFacing.SOUTH, "ME")), onMap = true)
    }

    private suspend fun settle() = delay(30)

    @Test
    fun reconnectBackoff_is2_5_10_30Seconds_thenGaveUp(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.REJECT)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            assertEquals(listOf(2_000L), rig.scheduled.map { it.first })
            for (expected in listOf(5_000L, 10_000L, 30_000L)) {
                rig.scheduled.last().second()
                settle()
                assertEquals(expected, rig.scheduled.last().first)
            }
            assertFalse(rig.session.state.gaveUp, "four retries scheduled, the last one is still to run")
            rig.scheduled.last().second()
            settle()
            assertEquals(4, rig.scheduled.size, "no fifth retry")
            assertTrue(rig.session.state.gaveUp)
            assertEquals(5, rig.rpc.tokenCalls)
        }

    @Test
    fun aDisconnectOfAConnectedRoom_schedulesTheFirstRetry(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            assertTrue(rig.session.state.connected)
            rig.fakeOf(0).emitDisconnected()
            assertFalse(rig.session.state.connected)
            assertEquals(listOf(2_000L), rig.scheduled.map { it.first })
        }

    @Test
    fun aCancelledConnect_disconnectsItsRoom_andDoesNotClearItsSuccessor(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.PENDING)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            assertEquals(1, rig.rooms.size)
            // a new activation while the first connect is still pending
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e2"))
            settle()
            assertEquals(2, rig.rooms.size)
            assertEquals(1, rig.fakeOf(0).disconnects, "the cancelled connect must not leave a room behind")
            // the late end of the first job must not have wiped the second job: no third connect is started by a map update
            rig.standOnMap()
            settle()
            assertEquals(2, rig.rooms.size)
            rig.fakeOf(1).resolveConnect!!()
            settle()
            assertTrue(rig.session.state.connected)
            assertEquals(0, rig.fakeOf(1).disconnects)
        }

    @Test
    fun anOffPacketThatWasOvertaken_isIgnored_aNewerOneIsApplied_generationZeroAlwaysApplies(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e2", generation = 11))
            rig.standOnMap()
            settle()
            assertTrue(rig.session.state.connected)
            // an "off" of the previous epoch (generation 10) arrives after the "on" (generation 11): ignored
            rig.session.applyState(EncounterProximityStateDto(active = false, epoch = "e1", generation = 10))
            assertTrue(rig.session.state.on)
            // a newer off is applied
            rig.session.applyState(EncounterProximityStateDto(active = false, epoch = "e2", generation = 13))
            assertFalse(rig.session.state.on)
            // an old server sends no generation: always applied
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e3"))
            assertTrue(rig.session.state.on)
        }

    @Test
    fun aNewEpoch_closesTheMicrophone_andItIsNeverReopenedByItself(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.toggleMicrophone(true)
            settle()
            assertTrue(rig.session.state.micOpen)
            assertEquals(1, rig.micOpened)
            // the same epoch again changes nothing
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            assertEquals(1, rig.rooms.size)
            assertTrue(rig.session.state.micOpen)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e2"))
            assertFalse(rig.session.state.micOpen)
            assertEquals(1, rig.fakeOf(0).disconnects)
            settle()
            assertEquals(2, rig.rooms.size)
            assertTrue(rig.session.state.connected)
            assertFalse(rig.session.state.micOpen, "the new room starts with a closed microphone")
            assertEquals(0, rig.fakeOf(1).microphoneCalls)
            assertEquals(1, rig.micOpened)
        }

    @Test
    fun switchedOff_tearsTheRoomDown_andDoesNotReconnect(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.applyState(EncounterProximityStateDto(active = false, epoch = "e1"))
            assertFalse(rig.session.state.on)
            assertFalse(rig.session.state.connected)
            assertEquals(1, rig.fakeOf(0).disconnects)
            rig.standOnMap()
            settle()
            assertEquals(1, rig.rooms.size)
            assertTrue(rig.scheduled.isEmpty())
        }

    private fun subscribe(
        room: FakeRoom,
        identity: String,
    ) {
        val track: dynamic = js("({ mediaStreamTrack: {} })")
        val participant: dynamic = js("({})")
        participant.identity = identity
        room.subscribedIdentities += identity
        room.listeners.getValue(RoomEvent.TrackSubscribed)(track, null, participant, null)
    }

    @Test
    fun switchedOff_leavesTheRoomAtOnce_butTheSoundFadesOutSoftly(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            subscribe(rig.fakeOf(0), "other")
            assertEquals(1, rig.world.gains.size)
            rig.session.applyState(EncounterProximityStateDto(active = false, epoch = "e1"))
            assertEquals(0, rig.fakeOf(0).disconnects, "the room stays connected while the sound fades")
            assertFalse(rig.session.state.micOpen)
            assertEquals(
                0.0,
                rig.world.gains[0]
                    .gain.target,
                "the gain fades towards silence",
            )
            rig.world.runScheduled()
            assertEquals(1, rig.fakeOf(0).disconnects, "the room is left when the fade ends")
            assertEquals(0, rig.world.elements.count { it.srcObject != null })
        }

    @Test
    fun aDisconnect_fadesTheSound_andSchedulesTheRetry(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            subscribe(rig.fakeOf(0), "other")
            rig.fakeOf(0).emitDisconnected()
            assertEquals(
                0.0,
                rig.world.gains[0]
                    .gain.target,
            )
            assertEquals(listOf(2_000L), rig.scheduled.map { it.first })
        }

    @Test
    fun aRefusedToken_withTheFunctionOff_endsQuietly_noRetry_noGaveUp(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.rpc.refuseToken = true
            rig.rpc.stateAnswer = EncounterProximityStateDto(active = false, epoch = "e1")
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            assertEquals(1, rig.rpc.tokenCalls)
            assertEquals(1, rig.rpc.stateCalls)
            assertFalse(rig.session.state.on)
            assertFalse(rig.session.state.gaveUp)
            assertTrue(rig.scheduled.isEmpty(), "no retry")
        }

    @Test
    fun aRefusedToken_withANewEpoch_reconnectsToTheNewEpoch(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.rpc.refuseToken = true
            rig.rpc.stateAnswer = EncounterProximityStateDto(active = true, epoch = "e2")
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.rpc.refuseToken = false
            settle()
            assertTrue(rig.rpc.tokenCalls >= 1)
            assertTrue(rig.session.state.on)
            assertFalse(rig.session.state.gaveUp)
        }

    @Test
    fun aRefusedToken_whileTheFunctionIsStillOn_isAnOrdinaryFailure_withRetry(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.rpc.refuseToken = true
            rig.rpc.stateAnswer = EncounterProximityStateDto(active = true, epoch = "e1")
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            assertEquals(listOf(2_000L), rig.scheduled.map { it.first })
        }

    @Test
    fun aSourceThatLeftTheMap_losesItsGain(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            subscribe(rig.fakeOf(0), "other")
            rig.session.onPositions(
                listOf(
                    EncounterMapPositionDto("me", 5, 5, EncounterMapFacing.SOUTH, "ME"),
                    EncounterMapPositionDto("other", 6, 5, EncounterMapFacing.SOUTH, "OT"),
                ),
                onMap = true,
            )
            assertTrue(
                (
                    rig.world.gains[0]
                        .gain.target as Double
                ) > 0.0,
                "in earshot: audible",
            )
            rig.session.onPositions(listOf(EncounterMapPositionDto("me", 5, 5, EncounterMapFacing.SOUTH, "ME")), onMap = true)
            assertEquals(
                0.0,
                rig.world.gains[0]
                    .gain.target,
                "left the map: silent",
            )
        }

    @Test
    fun aDeviceChange_thatEndedTheMicrophoneTrack_closesTheMicrophone_andNeverReopensIt(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.toggleMicrophone(true)
            settle()
            assertTrue(rig.session.state.micOpen)
            // a device change with a healthy track changes nothing
            rig.env.deviceHandlers.forEach { it() }
            assertTrue(rig.session.state.micOpen)
            rig.fakeOf(0).micTrackState = "ended"
            rig.env.deviceHandlers.forEach { it() }
            assertFalse(rig.session.state.micOpen)
            settle()
            val calls = rig.fakeOf(0).microphoneCalls
            rig.env.deviceHandlers.forEach { it() }
            settle()
            assertEquals(calls, rig.fakeOf(0).microphoneCalls, "never reopened, never closed twice")
        }

    @Test
    fun aVisibleTab_triesOnceToResumeTheAudio(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.primeAudio()
            val before = rig.world.resumeCalls
            rig.world.ctx.state = "suspended"
            rig.env.visibleHandlers.forEach { it() }
            assertEquals(before + 1, rig.world.resumeCalls)
        }

    @Test
    fun dispose_removesEveryBrowserListener_andReleasesTheAudio(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            subscribe(rig.fakeOf(0), "other")
            rig.session.dispose()
            assertEquals(2, rig.env.removed)
            assertTrue(rig.env.deviceHandlers.isEmpty() && rig.env.visibleHandlers.isEmpty())
            assertTrue(rig.world.closed)
            assertEquals(1, rig.fakeOf(0).disconnects)
        }

    @Test
    fun aFadeOfTheOldEpoch_doesNotTouchTheNewConnectionsSource(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            subscribe(rig.fakeOf(0), "other")
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e2"))
            settle()
            subscribe(rig.fakeOf(1), "other")
            rig.world.runScheduled()
            assertTrue(
                rig.world.elements
                    .last()
                    .srcObject != null,
                "the new connection's source is alive",
            )
        }

    @Test
    fun aTrackUnsubscribed_ofTheCurrentRoom_releasesTheSource(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            subscribe(rig.fakeOf(0), "other")
            assertTrue(rig.world.elements.any { it.srcObject != null }, "attached")
            val participant: dynamic = js("({})")
            participant.identity = "other"
            rig.fakeOf(0).listeners.getValue(RoomEvent.TrackUnsubscribed)(null, null, participant, null)
            rig.world.runScheduled()
            assertEquals(0, rig.world.elements.count { it.srcObject != null }, "released")
        }

    @Test
    fun aParticipantDisconnected_ofTheCurrentRoom_releasesTheSource(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            subscribe(rig.fakeOf(0), "other")
            val participant: dynamic = js("({})")
            participant.identity = "other"
            rig.fakeOf(0).listeners.getValue(RoomEvent.ParticipantDisconnected)(participant, null, null, null)
            rig.world.runScheduled()
            assertEquals(0, rig.world.elements.count { it.srcObject != null }, "released")
        }

    @Test
    fun aStatechangeOfTheAudioContext_reachesTheControls_blockedAndUnblocked(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.primeAudio()
            rig.lastState = null
            // iOS moves a running context to "interrupted" by itself: only the statechange event tells the controls
            rig.world.ctx.state = "interrupted"
            rig.world.ctx.onstatechange(null)
            assertTrue(rig.lastState?.audioBlocked == true, "'Ton aktivieren' appears")
            rig.world.ctx.state = "running"
            rig.world.ctx.onstatechange(null)
            assertTrue(rig.lastState?.audioBlocked == false, "and goes away again")
        }

    @Test
    fun aMicrophoneRequestThatEndsAfterTheRoomWasLeft_isClosedAgain(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.holdMicrophone = true
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.toggleMicrophone(true)
            settle()
            assertEquals(listOf(true), rig.fakeOf(0).microphoneArgs, "the permission dialog is still open")
            rig.session.applyState(EncounterProximityStateDto(active = false, epoch = "e1"))
            rig.fakeOf(0).releaseMicrophone()
            settle()
            assertEquals(listOf(true, false), rig.fakeOf(0).microphoneArgs, "the late grant is revoked at once, not after the fade")
            assertFalse(rig.session.state.micOpen)
            assertEquals(0, rig.micOpened, "the floor microphone is not muted for a microphone that never counted")
        }

    @Test
    fun tracksThatWereAlreadySubscribedAtTheEndOfTheConnect_arePickedUp(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.preSubscribed = listOf("other")
            rig.session.primeAudio()
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            assertTrue(rig.session.state.connected)
            assertEquals(1, rig.world.gains.size, "the already subscribed source is attached")
            assertEquals(setOf("other"), rig.session.state.openMics)
        }

    @Test
    fun eventsOfAnOldRoom_neverTouchTheAudioOfTheNewOne(): Promise<Unit> =
        GlobalScope.promise {
            val rig = Rig(ConnectMode.IMMEDIATE)
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e1"))
            rig.standOnMap()
            settle()
            rig.session.primeAudio()
            rig.session.applyState(EncounterProximityStateDto(active = true, epoch = "e2"))
            settle()
            subscribe(rig.fakeOf(1), "other")
            assertEquals(1, rig.world.gains.size)
            // the old room (kept for the fade) reports a track and the end of a participant
            subscribe(rig.fakeOf(0), "stranger")
            assertEquals(1, rig.world.gains.size, "a track of the left room is not attached")
            val participant: dynamic = js("({})")
            participant.identity = "other"
            rig.fakeOf(0).listeners.getValue(RoomEvent.ParticipantDisconnected)(participant, null, null, null)
            rig.fakeOf(0).listeners.getValue(RoomEvent.TrackUnsubscribed)(null, null, participant, null)
            assertTrue(rig.world.elements.any { it.srcObject != null }, "the new room's source of the same identity stays alive")
        }
}
