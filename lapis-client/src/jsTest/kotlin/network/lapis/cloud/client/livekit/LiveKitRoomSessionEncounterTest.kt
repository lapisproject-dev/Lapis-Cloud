package network.lapis.cloud.client.livekit

import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import network.lapis.cloud.client.encounter.EncounterReactionWire
import network.lapis.cloud.shared.domain.ENCOUNTER_BELL_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_BELL_PAYLOAD
import network.lapis.cloud.shared.domain.ENCOUNTER_BELL_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_BLESSING_PAYLOAD
import network.lapis.cloud.shared.domain.ENCOUNTER_BLESSING_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_FLOOR_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_FLOOR_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_REACTION_TOPIC
import network.lapis.cloud.shared.domain.ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES
import network.lapis.cloud.shared.domain.ENCOUNTER_SEAT_NUDGE_TOPIC
import network.lapis.cloud.shared.domain.EncounterFloorSignal
import network.lapis.cloud.shared.domain.EncounterReaction
import org.khronos.webgl.Uint8Array
import kotlin.js.Promise
import kotlin.js.unsafeCast
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private typealias EncounterRoomListener = (dynamic, dynamic, dynamic, dynamic) -> Unit

private fun encounterResolvedUnit(): Promise<Unit> = Promise { resolve, _ -> resolve(Unit) }

/**
 * V1.9.62 -- the encounter additions of [LiveKitRoomSession]: the runtime lock `publishEnabled = false` (second layer of the
 * listen-only rule: no SDK call, no device enumeration), the reaction topic whose sender is ALWAYS the SDK identity, the audio-autoplay
 * relay and `startAudio`.
 */
class LiveKitRoomSessionEncounterTest {
    private class FakeRoom {
        val listeners = mutableMapOf<String, EncounterRoomListener>()
        val published = mutableListOf<Pair<String?, Int>>()
        var cameraCalls = 0
        var microphoneCalls = 0
        var screenCalls = 0
        val screenArgs = mutableListOf<Pair<Boolean, dynamic>>()
        var unpublishCalls = 0
        var unpublishStopsTrack = false
        var deviceListCalls = 0
        var switchCalls = 0
        var startAudioCalls = 0
        var canPlay = false

        fun asRoom(): Room {
            val fake: dynamic = js("({})")
            fake.isRecording = false
            fake.remoteParticipants = js("([])")
            fake.canPlaybackAudio = canPlay
            val local: dynamic = js("({})")
            local.identity = "local"
            local.name = "Local"
            local.publishData = { data: Uint8Array, options: dynamic ->
                published += (options.topic as String?) to data.length
                encounterResolvedUnit()
            }
            local.setCameraEnabled = { _: Boolean ->
                cameraCalls++
                Promise.resolve(null)
            }
            local.setMicrophoneEnabled = { _: Boolean ->
                microphoneCalls++
                Promise.resolve(null)
            }
            local.getTrackPublication = { _: String ->
                val publication: dynamic = js("({})")
                publication.track = js("({})")
                publication
            }
            local.unpublishTrack = { _: dynamic, stop: Boolean ->
                unpublishCalls++
                unpublishStopsTrack = stop
                Promise.resolve(null)
            }
            local.setScreenShareEnabled = { enabled: Boolean, options: dynamic ->
                screenCalls++
                screenArgs.add(enabled to options)
                Promise.resolve(null)
            }
            fake.localParticipant = local
            fake.connect = { _: String, _: String -> encounterResolvedUnit() }
            fake.disconnect = { _: dynamic -> encounterResolvedUnit() }
            fake.getActiveDevice = { _: String -> "some-device" }
            fake.switchActiveDevice = { _: String, _: String, _: Boolean ->
                switchCalls++
                Promise.resolve(true)
            }
            fake.startAudio = {
                startAudioCalls++
                encounterResolvedUnit()
            }
            fake.on = { event: String, l: EncounterRoomListener ->
                listeners[event] = l
                fake
            }
            fake.off = { _: String, _: EncounterRoomListener -> fake }
            return fake.unsafeCast<Room>()
        }

        fun emitData(
            payload: Uint8Array,
            topic: String,
            identity: String = "remote-1",
        ) {
            val participant: dynamic = js("({})")
            participant.identity = identity
            participant.name = "Remote"
            listeners.getValue(RoomEvent.DataReceived)(payload, participant, null, topic)
        }

        /** V1.9.95: a packet WITHOUT a participant (what the server's SendData looks like to the SDK: `undefined`). */
        fun emitServerData(
            payload: Uint8Array,
            topic: String,
            participant: dynamic = undefined,
        ) {
            listeners.getValue(RoomEvent.DataReceived)(payload, participant, null, topic)
        }
    }

    private class Harness(
        publishEnabled: Boolean,
        canPlay: Boolean = false,
    ) {
        val fake = FakeRoom().also { it.canPlay = canPlay }
        val reactions = mutableListOf<Pair<String, EncounterReaction>>()
        val playback = mutableListOf<Boolean>()
        val seatNudges = mutableListOf<String>()
        var blessings = 0
        var bells = 0
        val floors = mutableListOf<EncounterFloorSignal>()
        var chats = 0

        val session =
            LiveKitRoomSession(
                onRemoteTrack = { _, _, _, _ -> },
                onRemoteTrackGone = { _, _, _ -> },
                onParticipantJoined = { _, _ -> },
                onParticipantLeft = { _ -> },
                onLocalVideoTrack = { _ -> },
                onLocalTrackMuteChanged = { _, _ -> },
                onRecordingStatusChanged = { _ -> },
                onActiveSpeakersChanged = { _ -> },
                onActiveDeviceChanged = { _, _ -> },
                onMediaDevicesChanged = {},
                onMediaDevicesError = { _, _ -> },
                onChat = { _ -> chats++ },
                onWhiteboardPreview = { _, _, _ -> },
                onWhiteboardCommit = { _, _, _ -> },
                onNotesCommit = { _, _, _ -> },
                onReconnecting = {},
                onReconnected = {},
                onDisconnected = { _ -> },
                roomFactory = { _ -> fake.asRoom() },
                publishEnabled = publishEnabled,
                onEncounterReaction = { sender, reaction -> reactions += sender to reaction },
                onAudioPlaybackChanged = { playback += it },
                onEncounterSeatNudge = { seatNudges += it },
                onEncounterBlessing = { blessings++ },
                onEncounterBell = { bells++ },
                onEncounterFloor = { floors += it },
            )
    }

    private fun bytesOf(text: String): Uint8Array {
        val encoded = text.encodeToByteArray()
        val array = Uint8Array(encoded.size)
        encoded.forEachIndexed { index, byte -> array.asDynamic()[index] = byte.toInt() and 0xff }
        return array
    }

    @Test
    fun publishDisabled_neverTouchesTheSdk_forCamera_microphone_screen_devices() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")

            assertEquals(ConferenceDeviceFailure.OTHER, h.session.setCamera(true))
            assertEquals(ConferenceDeviceFailure.OTHER, h.session.setMicrophone(true))
            h.session.setScreenShare(true)
            assertTrue(h.session.listDevices(ConferenceDeviceKind.MICROPHONE).isEmpty())
            assertEquals(null, h.session.activeDeviceId(ConferenceDeviceKind.CAMERA))
            assertEquals(ConferenceDeviceFailure.OTHER, h.session.switchDevice(ConferenceDeviceKind.CAMERA, "some-device"))

            assertEquals(0, h.fake.cameraCalls, "no camera call reached the SDK")
            assertEquals(0, h.fake.microphoneCalls)
            assertEquals(0, h.fake.screenCalls)
            assertEquals(0, h.fake.switchCalls)
        }

    @Test
    fun publishEnabled_isTheDefault_andTheConferenceKeepsWorking() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = true)
            h.session.connect("wss://example.invalid", "token")
            assertEquals(null, h.session.setCamera(true))
            assertEquals(null, h.session.setMicrophone(true))
            assertEquals(1, h.fake.cameraCalls)
            assertEquals(1, h.fake.microphoneCalls)
        }

    @Test
    fun screenShare_offersTheCurrentTab_andLeavesEverythingElseToTheSdkDefaults() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = true)
            h.session.connect("wss://example.invalid", "token")

            h.session.setScreenShare(true)
            h.session.setScreenShare(false)

            assertEquals(listOf(true, false), h.fake.screenArgs.map { it.first })
            val (_, options) = h.fake.screenArgs.first()
            assertEquals("include", options.selfBrowserSurface as String?)
            // no other key: audio, resolution and video stay on the SDK defaults
            val keys: Array<String> = js("Object.keys(options)")
            assertEquals(listOf("selfBrowserSurface"), keys.toList())
        }

    @Test
    fun aReaction_isAttributedToTheSdkIdentity_neverToAFieldOfThePayload() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitData(bytesOf("""{"r":"AMEN","s":"forged"}"""), ENCOUNTER_REACTION_TOPIC, identity = "real-identity")
            assertEquals(listOf("real-identity" to EncounterReaction.AMEN), h.reactions)
        }

    @Test
    fun hostileReactionPayloads_neverReachTheCallback_andNeverThrow() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            listOf(
                bytesOf("""{"r":"WAVE"}"""),
                bytesOf("not json"),
                bytesOf("""{"r":"AMEN","pad":"${"x".repeat(100)}"}"""),
                Uint8Array(64 * 1024),
                Uint8Array(0),
            ).forEach { h.fake.emitData(it, ENCOUNTER_REACTION_TOPIC) }
            assertTrue(h.reactions.isEmpty())
            assertEquals(0, h.chats)
        }

    @Test
    fun theReactionTopic_doesNotLeakIntoTheChat_andAChatPayloadIsNoReaction() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitData(bytesOf("""{"r":"AMEN"}"""), LiveKitRoomSession.CHAT_TOPIC)
            h.fake.emitData(bytesOf("""{"r":"AMEN"}"""), "lapis-something-else")
            assertTrue(h.reactions.isEmpty())
        }

    @Test
    fun sendEncounterReaction_publishesOneReliableSmallPacketOnTheTopic() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.session.sendEncounterReaction(EncounterReaction.HAND_LOWERED)
            assertEquals(
                listOf<Pair<String?, Int>>(ENCOUNTER_REACTION_TOPIC to EncounterReactionWire.encode(EncounterReaction.HAND_LOWERED).length),
                h.fake.published,
            )
            assertNotEquals(
                LiveKitRoomSession.CHAT_TOPIC,
                h.fake.published
                    .single()
                    .first,
            )
        }

    @Test
    fun theAudioAutoplayState_isSeededAfterConnect_andRelayedOnChange_andStartAudioIsForwarded() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false, canPlay = false)
            h.session.connect("wss://example.invalid", "token")
            assertEquals(listOf(false), h.playback, "seeded once after connect")
            h.fake.listeners.getValue(RoomEvent.AudioPlaybackStatusChanged)(true, null, null, null)
            assertEquals(listOf(false, true), h.playback)
            h.session.startAudio()
            assertEquals(1, h.fake.startAudioCalls)
        }

    // ── V1.9.79: the seat nudge ──────────────────────────────────────────────────

    @Test
    fun aSeatNudge_reportsOnlyTheSdkIdentity_andNeverReadsThePayload() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitData(bytesOf("""{"s":1}"""), ENCOUNTER_SEAT_NUDGE_TOPIC, identity = "real-identity")
            // a payload that is not even JSON is still a valid nudge: it is never decoded, only measured
            h.fake.emitData(bytesOf("junk"), ENCOUNTER_SEAT_NUDGE_TOPIC, identity = "other")
            assertEquals(listOf("real-identity", "other"), h.seatNudges)
        }

    @Test
    fun anOversizedSeatNudge_isDroppedUnread_andTheOtherTopicsDoNotTriggerIt() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitData(Uint8Array(ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES + 1), ENCOUNTER_SEAT_NUDGE_TOPIC)
            h.fake.emitData(Uint8Array(64 * 1024), ENCOUNTER_SEAT_NUDGE_TOPIC)
            h.fake.emitData(bytesOf("""{"s":1}"""), ENCOUNTER_REACTION_TOPIC)
            h.fake.emitData(bytesOf("""{"s":1}"""), LiveKitRoomSession.CHAT_TOPIC)
            assertTrue(h.seatNudges.isEmpty())
            assertTrue(h.reactions.isEmpty())
        }

    @Test
    fun sendEncounterSeatNudge_publishesOneReliableTinyPacketOnItsOwnTopic() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.session.sendEncounterSeatNudge()
            val (topic, length) = h.fake.published.single()
            assertEquals(ENCOUNTER_SEAT_NUDGE_TOPIC, topic)
            assertTrue(length <= ENCOUNTER_SEAT_NUDGE_MAX_PAYLOAD_BYTES, "the nudge fits the receiver's size limit: $length")
        }

    // ── V1.9.95: the blessing is accepted from the server only ────────────────────────────────────────────────────────────────

    @Test
    fun aBlessing_withoutAParticipant_isAccepted_andNothingOfItsPayloadIsRead() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitServerData(bytesOf(ENCOUNTER_BLESSING_PAYLOAD), ENCOUNTER_BLESSING_TOPIC)
            // the content is irrelevant: any 1..16 byte packet from the server counts, even one that is no JSON at all
            h.fake.emitServerData(bytesOf("not json"), ENCOUNTER_BLESSING_TOPIC)
            h.fake.emitServerData(bytesOf("x"), ENCOUNTER_BLESSING_TOPIC, participant = null)
            assertEquals(3, h.blessings)
        }

    @Test
    fun aBlessing_fromAParticipant_isNeverAccepted_whoeverTheSenderIs() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitData(bytesOf(ENCOUNTER_BLESSING_PAYLOAD), ENCOUNTER_BLESSING_TOPIC, identity = "a-congregation-member")
            h.fake.emitData(bytesOf(ENCOUNTER_BLESSING_PAYLOAD), ENCOUNTER_BLESSING_TOPIC, identity = "the-pulpit")
            assertEquals(0, h.blessings)
        }

    @Test
    fun aBlessing_ofTheWrongSize_orOnAnotherTopic_isDropped() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitServerData(Uint8Array(0), ENCOUNTER_BLESSING_TOPIC)
            h.fake.emitServerData(Uint8Array(ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES + 1), ENCOUNTER_BLESSING_TOPIC)
            h.fake.emitServerData(bytesOf(ENCOUNTER_BLESSING_PAYLOAD), "lapis-encounter-other")
            h.fake.emitServerData(bytesOf(ENCOUNTER_BLESSING_PAYLOAD), ENCOUNTER_REACTION_TOPIC)
            assertEquals(0, h.blessings)
            assertTrue(h.reactions.isEmpty())
        }

    @Test
    fun theAcceptanceRule_isPure() {
        assertTrue(encounterBlessingPacketAccepted(fromParticipant = false, payloadLength = 7))
        assertTrue(encounterBlessingPacketAccepted(fromParticipant = false, payloadLength = 1))
        assertTrue(encounterBlessingPacketAccepted(fromParticipant = false, payloadLength = ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES))
        assertTrue(!encounterBlessingPacketAccepted(fromParticipant = true, payloadLength = 7))
        assertTrue(!encounterBlessingPacketAccepted(fromParticipant = false, payloadLength = 0))
        assertTrue(!encounterBlessingPacketAccepted(fromParticipant = false, payloadLength = ENCOUNTER_BLESSING_MAX_PAYLOAD_BYTES + 1))
    }

    // ── V1.9.96: the bell is accepted from the server only, and never mixes with the blessing ───────────────────────────────────

    @Test
    fun aBell_withoutAParticipant_reachesTheCallbackOnce_andNothingOfItsPayloadIsRead() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitServerData(bytesOf(ENCOUNTER_BELL_PAYLOAD), ENCOUNTER_BELL_TOPIC)
            assertEquals(1, h.bells)
            h.fake.emitServerData(bytesOf("not json"), ENCOUNTER_BELL_TOPIC)
            assertEquals(2, h.bells, "the content is irrelevant")
            assertEquals(0, h.blessings, "a bell is never a blessing")
        }

    @Test
    fun aBell_fromAParticipant_orOfTheWrongSize_isNeverAccepted() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitData(bytesOf(ENCOUNTER_BELL_PAYLOAD), ENCOUNTER_BELL_TOPIC, identity = "the-pulpit")
            h.fake.emitServerData(Uint8Array(0), ENCOUNTER_BELL_TOPIC)
            h.fake.emitServerData(Uint8Array(ENCOUNTER_BELL_MAX_PAYLOAD_BYTES + 1), ENCOUNTER_BELL_TOPIC)
            assertEquals(0, h.bells)
        }

    @Test
    fun theBlessingTopic_doesNotRingTheBell_andTheBellTopicDoesNotBless() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitServerData(bytesOf(ENCOUNTER_BLESSING_PAYLOAD), ENCOUNTER_BLESSING_TOPIC)
            assertEquals(0, h.bells)
            assertEquals(1, h.blessings)
            h.fake.emitServerData(bytesOf(ENCOUNTER_BELL_PAYLOAD), ENCOUNTER_BELL_TOPIC)
            assertEquals(1, h.bells)
            assertEquals(1, h.blessings)
        }

    // ── V1.9.138: the floor packet is accepted from the server only, and the floor microphone is the one narrow media path ────────

    @Test
    fun aFloorPacket_withoutAParticipant_isParsed_andReachesTheCallback() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitServerData(bytesOf("""{"s":"ON","t":118}"""), ENCOUNTER_FLOOR_TOPIC)
            h.fake.emitServerData(bytesOf("""{"s":"YOU","t":90}"""), ENCOUNTER_FLOOR_TOPIC)
            h.fake.emitServerData(bytesOf("""{"s":"OFF"}"""), ENCOUNTER_FLOOR_TOPIC)
            assertEquals(listOf(EncounterFloorSignal.On(118), EncounterFloorSignal.You(90), EncounterFloorSignal.Off), h.floors)
        }

    @Test
    fun aFloorPacket_fromAParticipant_isAForgery_whoeverTheSenderIs() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.fake.emitData(bytesOf("""{"s":"YOU","t":600}"""), ENCOUNTER_FLOOR_TOPIC, identity = "a-congregation-member")
            h.fake.emitData(bytesOf("""{"s":"OFF"}"""), ENCOUNTER_FLOOR_TOPIC, identity = "the-pulpit")
            assertTrue(h.floors.isEmpty())
        }

    @Test
    fun malformedOrOversizedFloorPackets_areDropped_andNeverThrow() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            listOf(
                Uint8Array(0),
                Uint8Array(ENCOUNTER_FLOOR_MAX_PAYLOAD_BYTES + 1),
                bytesOf("not json"),
                bytesOf("""{"s":"YOU"}"""),
                bytesOf("""{"s":"ON","t":601}"""),
                bytesOf("""{"s":"ON","t":5,"who":"x"}"""),
                bytesOf("""{"s":"GIVE","t":5}"""),
            ).forEach { h.fake.emitServerData(it, ENCOUNTER_FLOOR_TOPIC) }
            h.fake.emitServerData(bytesOf("""{"s":"ON","t":5}"""), "lapis-encounter-other")
            assertTrue(h.floors.isEmpty())
            assertEquals(0, h.blessings)
            assertEquals(0, h.bells)
        }

    @Test
    fun theFloorMicrophone_isRefused_untilTheServerGrantOpensIt_andNothingReachesTheSdk() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            assertEquals(ConferenceDeviceFailure.OTHER, h.session.setFloorMicrophone(true))
            assertEquals(0, h.fake.microphoneCalls)
        }

    @Test
    fun anOpenedFloorMicrophone_switchesOnlyTheMicrophoneOn_andCameraAndScreenStayLocked() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.session.openFloorMicrophone()
            assertEquals(null, h.session.setFloorMicrophone(true))
            assertEquals(1, h.fake.microphoneCalls)
            assertEquals(ConferenceDeviceFailure.OTHER, h.session.setCamera(true))
            assertEquals(ConferenceDeviceFailure.OTHER, h.session.setMicrophone(true), "the general microphone call stays locked")
            h.session.setScreenShare(true)
            assertTrue(h.session.listDevices(ConferenceDeviceKind.MICROPHONE).isEmpty())
            assertEquals(0, h.fake.cameraCalls)
            assertEquals(0, h.fake.screenCalls)
            assertEquals(1, h.fake.microphoneCalls)
        }

    @Test
    fun closingTheFloorMicrophone_unpublishesTheTrack_stopsIt_andClosesTheWayIn() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.connect("wss://example.invalid", "token")
            h.session.openFloorMicrophone()
            h.session.setFloorMicrophone(true)
            h.session.closeFloorMicrophone()
            assertEquals(1, h.fake.unpublishCalls, "unpublished, not merely muted")
            assertTrue(h.fake.unpublishStopsTrack, "and the device released")
            assertEquals(ConferenceDeviceFailure.OTHER, h.session.setFloorMicrophone(true), "closed for good")
            assertEquals(1, h.fake.microphoneCalls)
        }

    @Test
    fun closingTheFloorMicrophone_withoutARoom_orWithoutATrack_neverThrows() =
        GlobalScope.promise {
            val h = Harness(publishEnabled = false)
            h.session.closeFloorMicrophone()
            h.session.connect("wss://example.invalid", "token")
            h.session.setFloorMicrophone(false)
            assertEquals(1, h.fake.unpublishCalls)
        }
}
