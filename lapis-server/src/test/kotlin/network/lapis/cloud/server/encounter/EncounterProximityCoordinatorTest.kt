package network.lapis.cloud.server.encounter

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import kotlin.uuid.Uuid

/**
 * V1.9.362 -- the coordinator against a fake LiveKit, no database: the enforcement (the proximity token cannot subscribe, so removing the
 * ineligible is the only privacy control), the activation rollback, a listing that finishes after the room was replaced, and the cleanup.
 */
class EncounterProximityCoordinatorTest :
    FunSpec({
        class Rig(
            listEveryTicks: Int = 1,
        ) {
            val liveKit = FakeEncounterLiveKit()
            val mapState = EncounterMapState()
            val moderation = EncounterModerationState()
            val seated = HashSet<Uuid>()
            val tables =
                object : EncounterTableState() {
                    override fun assignmentOf(
                        sessionRoomId: Uuid,
                        memberId: Uuid,
                        now: kotlin.time.Instant,
                    ): Assignment? =
                        if (memberId in seated) {
                            Assignment(table = 1, seat = 1, room = "t", generation = 1, quieted = false)
                        } else {
                            null
                        }
                }
            val state = EncounterProximityState(roomSecret = ByteArray(32) { it.toByte() })
            val planner = EncounterProximityPlanner(monoMs = { System.nanoTime() / 1_000_000 })
            val coordinator =
                EncounterProximityCoordinator(
                    liveKit = liveKit,
                    mapState = mapState,
                    tableState = tables,
                    moderationState = moderation,
                    proximityState = state,
                    planner = planner,
                    liveKitEnabled = true,
                    instanceEnabled = true,
                    listEveryTicks = listEveryTicks,
                )
            val space = Uuid.random()
            val session = Uuid.random()

            fun walker(): Uuid {
                val member = Uuid.random()
                mapState
                    .enter(
                        spaceId = space,
                        sessionRoomId = session,
                        livekitRoom = "main",
                        layout = EncounterRoomLayout.HALL,
                        memberId = member,
                        initials = "AB",
                    ).shouldBeInstanceOf<EncounterMapState.EnterOutcome.Ok>()
                return member
            }

            suspend fun activate(): String {
                coordinator.activate(sessionRoomId = session, mainRoom = "main")?.active shouldBe true
                return state.activeOf(session)!!.livekitRoom
            }
        }

        test("enforcement: somebody at a table, blocked, silenced or not on the map is removed; a free walker stays") {
            val r = Rig()
            val ok = r.walker()
            val atTable = r.walker().also { r.seated += it }
            val blocked = r.walker().also { r.moderation.block(sessionRoomId = r.session, memberId = it) }
            val silenced = r.walker().also { r.moderation.silence(sessionRoomId = r.session, memberId = it) }
            val offMap = Uuid.random()
            val room = r.activate()
            listOf(ok, atTable, blocked, silenced, offMap).forEach { r.liveKit.connect(room = room, identity = it.toString()) }
            r.coordinator.tick()
            val gone =
                r.liveKit.removed
                    .filter { it.first == room }
                    .map { it.second }
            gone shouldContain atTable.toString()
            gone shouldContain blocked.toString()
            gone shouldContain silenced.toString()
            gone shouldContain offMap.toString()
            gone shouldNotContain ok.toString()
        }

        test("a person who sits down later is removed on the next listing") {
            val r = Rig()
            val a = r.walker()
            val room = r.activate()
            r.liveKit.connect(room = room, identity = a.toString())
            r.coordinator.tick()
            r.liveKit.removed.isEmpty() shouldBe true
            r.seated += a
            r.coordinator.tick()
            r.liveKit.removed shouldContain (room to a.toString())
        }

        test("activation rollback: when createRoom fails the previous room is deleted and the session ends inactive") {
            val r = Rig()
            r.walker()
            val first = r.activate()
            r.liveKit.failCreateRoom = true
            shouldThrow<LiveKitAdminException> { r.coordinator.activate(sessionRoomId = r.session, mainRoom = "main") }
            r.state.activeOf(r.session) shouldBe null
            r.liveKit.deletedRooms shouldContain first
            r.liveKit.failCreateRoom = false
            r.coordinator.activate(sessionRoomId = r.session, mainRoom = "main")?.active shouldBe true
        }

        test("a listing that finishes after the room was replaced is not used for the new room") {
            val r = Rig(listEveryTicks = 1_000)
            val a = r.walker()
            val oldRoom = r.activate()
            r.liveKit.connect(room = oldRoom, identity = a.toString())
            var newRoom = ""
            r.liveKit.afterNextListSnapshot = { newRoom = r.activate() }
            r.coordinator.tick()
            (newRoom != oldRoom) shouldBe true
            // somebody ineligible joins the NEW room; the next tick must list that room afresh (the stale listing is not carried over)
            val intruder = Uuid.random()
            r.liveKit.connect(room = newRoom, identity = intruder.toString())
            r.coordinator.tick()
            r.liveKit.removed shouldContain (newRoom to intruder.toString())
            r.liveKit.subscriptionCalls.none { it.room == newRoom && it.identity == intruder.toString() } shouldBe true
        }

        test("retainOnly drops and deletes the sessions that are gone and keeps the open ones") {
            val r = Rig()
            val other = Uuid.random()
            val keptRoom = r.activate()
            val goneActivation = r.state.activate(sessionRoomId = other, mainRoom = "other-main")!!
            r.liveKit.createRoom(name = goneActivation.current.livekitRoom, maxParticipants = 25, emptyTimeoutSeconds = 60)
            r.coordinator.retainOnly(setOf(r.session))
            r.state.activeOf(other) shouldBe null
            r.liveKit.deletedRooms shouldContain goneActivation.current.livekitRoom
            r.state.activeOf(r.session)?.livekitRoom shouldBe keptRoom
            r.liveKit.deletedRooms shouldNotContain keptRoom
        }

        test("sweepOrphans deletes unknown proximity rooms only") {
            val r = Rig()
            val known = r.activate()
            r.liveKit.createRoom(name = "${EncounterProximityState.ROOM_PREFIX}orphan", maxParticipants = 25, emptyTimeoutSeconds = 60)
            r.liveKit.createRoom(name = "lc-some-main-room", maxParticipants = 25, emptyTimeoutSeconds = 60)
            r.coordinator.sweepOrphans()
            r.liveKit.deletedRooms shouldContain "${EncounterProximityState.ROOM_PREFIX}orphan"
            r.liveKit.deletedRooms shouldNotContain known
            r.liveKit.deletedRooms shouldNotContain "lc-some-main-room"
        }
    })
