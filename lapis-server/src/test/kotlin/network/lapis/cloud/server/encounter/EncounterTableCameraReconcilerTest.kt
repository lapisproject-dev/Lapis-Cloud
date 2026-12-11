package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.conference.LiveKitTrackInfo
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val T0 = Instant.parse("2026-12-11T10:00:00Z")

/** V1.9.365 -- the reconciler's camera rules (tamper tests): a camera only with a grant, never a screen, an oversized bubble is muted, then barred, then rotated. */
class EncounterTableCameraReconcilerTest :
    FunSpec({
        val session = Uuid.random()
        val a = Uuid.random()
        val b = Uuid.random()

        class Rig {
            val liveKit = FakeEncounterLiveKit()
            val state = EncounterTableState()
            val now: Instant = T0
            val reconciler =
                EncounterTableReconciler(liveKitAdminClient = liveKit, tableState = state, liveKitEnabled = true, clock = { now })

            suspend fun sit(
                who: Uuid,
                table: Int,
                seat: Int,
            ): EncounterTableState.Assignment {
                val out =
                    state.join(
                        sessionRoomId = session,
                        memberId = who,
                        table = table,
                        seat = seat,
                        present = setOf(a, b),
                        seatsPerTable = 4,
                        now = now,
                    ) as EncounterTableState.JoinOutcome.Ok
                EncounterTableRooms.apply(liveKit = liveKit, rotations = out.rotations)
                return out.assignment
            }

            fun grant(
                who: Uuid,
                asg: EncounterTableState.Assignment,
            ) = state.commitCameraGrant(
                sessionRoomId = session,
                memberId = who,
                room = asg.room,
                generation = asg.generation,
                epoch = state.cameraEpoch(session),
            )

            fun publish(
                room: String,
                who: Uuid,
                track: LiveKitTrackInfo,
            ) {
                liveKit.connect(room = room, identity = who.toString())
                liveKit.tracks[room to who.toString()] = listOf(track)
            }
        }

        val bubble = LiveKitTrackInfo(sid = "TR_cam1", type = "VIDEO", source = "CAMERA", width = 320, height = 240)

        test("a permitted camera of 320x240 leaves the table alone") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.grant(who = a, asg = asg) shouldBe true
            rig.publish(room = asg.room, who = a, track = bubble)
            rig.reconciler.tick()
            rig.liveKit.deletedRooms shouldNotContain asg.room
            rig.liveKit.mutedCameras.shouldBeEmpty()
        }

        test("a camera without a grant (guest, lock, switch off, forged or stale token) rotates the table") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.publish(room = asg.room, who = a, track = bubble)
            rig.reconciler.tick()
            rig.liveKit.deletedRooms shouldContain asg.room
        }

        test("a barred person's camera rotates the table even though they sit there") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.grant(who = a, asg = asg) shouldBe true
            rig.state.barCamera(roomName = asg.room, identity = a.toString())
            rig.publish(room = asg.room, who = a, track = bubble)
            rig.reconciler.tick()
            rig.liveKit.deletedRooms shouldContain asg.room
        }

        test("a screen share or an unknown source always rotates, even with a camera grant") {
            listOf("SCREEN_SHARE", "SCREEN_SHARE_AUDIO", "UNKNOWN").forEach { source ->
                val rig = Rig()
                val asg = rig.sit(who = a, table = 0, seat = 0)
                rig.grant(who = a, asg = asg) shouldBe true
                rig.publish(room = asg.room, who = a, track = LiveKitTrackInfo(sid = "TR_x", type = "VIDEO", source = source))
                rig.reconciler.tick()
                rig.liveKit.deletedRooms shouldContain asg.room
            }
        }

        test("an oversized or simulcast camera is muted first, then barred and stripped of the permission, without a rotation") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.grant(who = a, asg = asg) shouldBe true
            rig.publish(room = asg.room, who = a, track = bubble.copy(width = 1280, height = 720))
            rig.reconciler.tick()
            rig.liveKit.mutedCameras.map { it.third } shouldBe listOf("TR_cam1")
            rig.liveKit.deletedRooms shouldNotContain asg.room
            // the person unmutes and keeps sending a large picture: the second strike bars
            rig.liveKit.tracks[asg.room to a.toString()] = listOf(bubble.copy(width = 1280, height = 720, muted = false))
            rig.reconciler.tick()
            rig.state.isCameraBarred(sessionRoomId = session, memberId = a) shouldBe true
            val update = rig.liveKit.permissionUpdates.last()
            update.third.canPublishSources shouldBe listOf("MICROPHONE")
            update.third.canPublishData shouldBe false
            rig.liveKit.deletedRooms shouldNotContain asg.room
            // still sending: no grant any more, the hard boundary rotates
            rig.reconciler.tick()
            rig.liveKit.deletedRooms shouldContain asg.room
        }

        test("simulcast alone counts as oversized") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.grant(who = a, asg = asg) shouldBe true
            rig.publish(room = asg.room, who = a, track = bubble.copy(simulcast = true))
            rig.reconciler.tick()
            rig.liveKit.mutedCameras.size shouldBe 1
        }

        test("a failed mute withdraws the strike: the person is not barred without ever having been muted") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.grant(who = a, asg = asg) shouldBe true
            rig.publish(room = asg.room, who = a, track = bubble.copy(width = 1280, height = 720))
            rig.liveKit.failMute = true
            rig.reconciler.tick()
            rig.liveKit.mutedCameras.shouldBeEmpty()
            rig.state.isCameraBarred(sessionRoomId = session, memberId = a) shouldBe false
            // LiveKit recovers: the next tick is strike 1 (a mute), not strike 2 (a bar)
            rig.liveKit.failMute = false
            rig.reconciler.tick()
            rig.liveKit.mutedCameras.map { it.third } shouldBe listOf("TR_cam1")
            rig.state.isCameraBarred(sessionRoomId = session, memberId = a) shouldBe false
        }

        test("two oversized camera tracks of one person in one tick are one strike, both muted") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.grant(who = a, asg = asg) shouldBe true
            rig.liveKit.connect(room = asg.room, identity = a.toString())
            rig.liveKit.tracks[asg.room to a.toString()] =
                listOf(
                    bubble.copy(sid = "TR_a", width = 1280, height = 720),
                    bubble.copy(sid = "TR_b", width = 1280, height = 720),
                )
            rig.reconciler.tick()
            rig.liveKit.mutedCameras
                .map { it.third }
                .toSet() shouldBe setOf("TR_a", "TR_b")
            rig.state.isCameraBarred(sessionRoomId = session, memberId = a) shouldBe false
        }

        test("a camera in a quieted table rotates it") {
            val rig = Rig()
            val asg = rig.sit(who = a, table = 0, seat = 0)
            rig.grant(who = a, asg = asg) shouldBe true
            val quiet = rig.state.quiet(sessionRoomId = session, table = 0, until = T0 + 5.minutes, now = T0)!!
            EncounterTableRooms.apply(liveKit = rig.liveKit, rotations = listOf(quiet))
            val fresh = rig.state.assignmentOf(sessionRoomId = session, memberId = a, now = T0)!!
            rig.publish(room = fresh.room, who = a, track = bubble)
            rig.reconciler.tick()
            rig.liveKit.deletedRooms shouldContain fresh.room
        }
    })
