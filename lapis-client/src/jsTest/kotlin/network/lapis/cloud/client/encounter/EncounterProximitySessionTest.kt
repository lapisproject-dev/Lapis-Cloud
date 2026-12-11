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
        var microphoneCalls = 0
        var resolveConnect: (() -> Unit)? = null

        fun asRoom(): Room {
            val fake: dynamic = js("({})")
            fake.remoteParticipants = js("({ forEach: function () {} })")
            val local: dynamic = js("({})")
            local.setMicrophoneEnabled = { _: Boolean ->
                microphoneCalls++
                Promise.resolve(null)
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
                Promise.resolve(Unit)
            }
            fake.on = { event: String, l: dynamic ->
                listeners[event] = l
                fake
            }
            return fake.unsafeCast<Room>()
        }

        fun emitDisconnected() {
            val l = listeners.getValue(RoomEvent.Disconnected)
            l(null, null, null, null)
        }
    }

    private class FakeProximityRpc(
        private val inner: IEncounterSpaceService = FakeMapService(),
    ) : IEncounterSpaceService by inner {
        var tokenCalls = 0

        override suspend fun proximityToken(spaceId: String): EncounterProximityTokenDto {
            tokenCalls++
            return EncounterProximityTokenDto(url = "wss://x", token = "t", expiresAt = LocalDateTime(2099, 1, 1, 0, 0))
        }
    }

    private class Rig(
        mode: ConnectMode,
    ) {
        val rooms = mutableListOf<FakeRoom>()
        var nextMode = mode
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val rpc = FakeProximityRpc()
        var micOpened = 0
        var lastState: EncounterProximityUiState? = null

        val session =
            EncounterProximitySession(
                spaceId = "space",
                selfId = "me",
                rpc = rpc,
                scope = GlobalScope,
                audio = EncounterProximityAudio(factory = EncounterAudioContextFactory { null }),
                roomFactory = { _ -> FakeRoom(nextMode).also { rooms += it }.asRoom() },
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
}
