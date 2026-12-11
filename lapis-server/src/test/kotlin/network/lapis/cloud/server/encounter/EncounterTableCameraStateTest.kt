package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val T0 = Instant.parse("2026-12-11T10:00:00Z")

/** V1.9.365 -- the memory-only camera grants of [EncounterTableState]: epoch, generation, rotation, leaving, bar, selective revocation. */
class EncounterTableCameraStateTest :
    FunSpec({
        val session = Uuid.random()
        val a = Uuid.random()
        val b = Uuid.random()
        val c = Uuid.random()

        fun EncounterTableState.sit(
            who: Uuid,
            table: Int,
            seat: Int,
        ): EncounterTableState.Assignment =
            (
                join(
                    sessionRoomId = session,
                    memberId = who,
                    table = table,
                    seat = seat,
                    present = setOf(a, b, c),
                    seatsPerTable = 4,
                    now = T0,
                ) as EncounterTableState.JoinOutcome.Ok
            ).assignment

        fun EncounterTableState.grant(
            who: Uuid,
            asg: EncounterTableState.Assignment,
            epoch: Long = cameraEpoch(session),
        ) = commitCameraGrant(sessionRoomId = session, memberId = who, room = asg.room, generation = asg.generation, epoch = epoch)

        test("a grant is committed only for the current room, generation and epoch") {
            val state = EncounterTableState()
            val asg = state.sit(who = a, table = 0, seat = 0)
            state.grant(who = a, asg = asg) shouldBe true
            state.activeRooms(T0)[asg.room]!!.cameraIdentities shouldBe setOf(a.toString())
            state.commitCameraGrant(
                sessionRoomId = session,
                memberId = a,
                room = "lc-et-other",
                generation = asg.generation,
                epoch = state.cameraEpoch(session),
            ) shouldBe
                false
            state.commitCameraGrant(
                sessionRoomId = session,
                memberId = a,
                room = asg.room,
                generation = asg.generation + 1,
                epoch = state.cameraEpoch(session),
            ) shouldBe
                false
            state.grant(who = a, asg = asg, epoch = state.cameraEpoch(session) + 1) shouldBe false
            state.grant(who = c, asg = asg) shouldBe false // does not sit there
        }

        test("a rotation empties the grants and strikes but not the bar") {
            val state = EncounterTableState()
            val asg = state.sit(who = a, table = 0, seat = 0)
            state.sit(who = b, table = 0, seat = 1)
            state.grant(who = a, asg = asg) shouldBe true
            state.cameraStrike(roomName = asg.room, identity = a.toString()) shouldBe 1
            val rotated = state.rotateRoom(asg.room)!!
            state.activeRooms(T0)[rotated.newRoom]!!.cameraIdentities.shouldBeEmpty()
            val fresh = state.assignmentOf(sessionRoomId = session, memberId = a, now = T0)!!
            state.cameraStrike(roomName = fresh.room, identity = a.toString()) shouldBe 1 // the strike count restarted
            state.barCamera(roomName = fresh.room, identity = a.toString())
            state.isCameraBarred(sessionRoomId = session, memberId = a) shouldBe true
            state.rotateRoom(fresh.room)
            state.isCameraBarred(sessionRoomId = session, memberId = a) shouldBe true
            val again = state.assignmentOf(sessionRoomId = session, memberId = a, now = T0)!!
            state.grant(who = a, asg = again) shouldBe false
        }

        test("leaving the table forgets the grant, the strikes and the bar") {
            val state = EncounterTableState()
            val asg = state.sit(who = a, table = 0, seat = 0)
            state.sit(who = b, table = 0, seat = 1)
            state.grant(who = a, asg = asg) shouldBe true
            state.barCamera(roomName = asg.room, identity = a.toString())
            state.leave(sessionRoomId = session, memberId = a)
            state.isCameraBarred(sessionRoomId = session, memberId = a) shouldBe false
            val again = state.sit(who = a, table = 0, seat = 0)
            state.grant(who = a, asg = again) shouldBe true
        }

        test("revokeCameras rotates only the tables that hold a camera and bumps the epoch") {
            val state = EncounterTableState()
            val withCamera = state.sit(who = a, table = 0, seat = 0)
            val without = state.sit(who = b, table = 1, seat = 0)
            state.grant(who = a, asg = withCamera) shouldBe true
            val epochBefore = state.cameraEpoch(session)
            val rotations = state.revokeCameras(session)
            rotations.map { it.oldRoom } shouldBe listOf(withCamera.room)
            state.assignmentOf(sessionRoomId = session, memberId = b, now = T0)!!.room shouldBe without.room
            (state.cameraEpoch(session) > epochBefore) shouldBe true
            state.grant(who = a, asg = withCamera, epoch = epochBefore) shouldBe false // an in-flight token cannot commit
            state.revokeCameras(session).shouldBeEmpty() // nothing left to rotate
        }

        test("strikes count per person and an unknown room or identity counts nothing") {
            val state = EncounterTableState()
            val asg = state.sit(who = a, table = 0, seat = 0)
            state.cameraStrike(roomName = asg.room, identity = a.toString()) shouldBe 1
            state.cameraStrike(roomName = asg.room, identity = a.toString()) shouldBe 2
            state.cameraStrike(roomName = asg.room, identity = c.toString()) shouldBe 0
            state.cameraStrike(roomName = "lc-et-unknown", identity = a.toString()) shouldBe 0
            state.cameraStrike(roomName = asg.room, identity = "not-a-uuid") shouldBe 0
        }
    })
