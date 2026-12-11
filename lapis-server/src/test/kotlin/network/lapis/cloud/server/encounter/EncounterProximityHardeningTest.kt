package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.server.conference.LiveKitTrackInfo
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.encounterProximityPacket
import kotlin.uuid.Uuid

/**
 * V1.9.363 -- the hardened coordinator on a controlled clock against a fake LiveKit: backoff, 429, fail-closed removal, the immediate removal of the
 * ineligible, forced listing for newcomers, races (activation / switch-off during a suspended call), a hanging LiveKit, the automatic switch-off,
 * restart cleanup and a 25 x 8 simulation. The simulation is a model with a fake LiveKit, NOT a load test.
 */
class EncounterProximityHardeningTest :
    FunSpec({
        class Rig(
            listEveryTicks: Int = 1,
            giveUpMs: Long = 60_000L,
            callTimeoutMs: Long = 2_000L,
            maxListenerFailures: Int = 5,
            tickBudgetMs: Long = 1_000L,
        ) {
            var now = 1_000_000L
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
                        if (memberId in seated) Assignment(table = 1, seat = 1, room = "t", generation = 1, quieted = false) else null
                }
            val state = EncounterProximityState(roomSecret = ByteArray(32) { it.toByte() })
            val planner = EncounterProximityPlanner(monoMs = { now })
            val backoff = EncounterProximityBackoff(monoMs = { now }, jitter = { 0.5 })
            val stats = EncounterProximityStats()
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
                    monoMs = { now },
                    backoff = backoff,
                    stats = stats,
                    callTimeoutMs = callTimeoutMs,
                    sessionGiveUpMs = giveUpMs,
                    maxListenerFailures = maxListenerFailures,
                    tickBudgetMs = tickBudgetMs,
                )
            val space = Uuid.random()
            val session = Uuid.random()

            fun walker(
                onSpace: Uuid = space,
                onSession: Uuid = session,
            ): Uuid {
                val member = Uuid.random()
                mapState
                    .enter(
                        spaceId = onSpace,
                        sessionRoomId = onSession,
                        livekitRoom = "main",
                        layout = EncounterRoomLayout.HALL,
                        memberId = member,
                        initials = "AB",
                    ).shouldBeInstanceOf<EncounterMapState.EnterOutcome.Ok>()
                return member
            }

            suspend fun activate(
                onSession: Uuid = session,
                mainRoom: String = "main",
            ): String {
                coordinator.activate(sessionRoomId = onSession, mainRoom = mainRoom)?.active shouldBe true
                return state.activeOf(onSession)!!.livekitRoom
            }

            fun connect(
                room: String,
                member: Uuid,
                mic: Boolean = false,
            ) {
                liveKit.connect(room = room, identity = member.toString())
                if (mic) {
                    liveKit.tracks[room to member.toString()] =
                        listOf(LiveKitTrackInfo(sid = "TR_$member", type = "AUDIO", source = "MICROPHONE"))
                }
            }

            suspend fun tick(advanceMs: Long = 200L) {
                coordinator.tick()
                now += advanceMs
            }
        }

        test("429: the session sends nothing until the backoff is over, then continues") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.connect(room, b, mic = true)
            r.liveKit.rateLimitNext = 1
            r.tick()
            r.stats.totals().rateLimited shouldBe 1L
            r.liveKit.subscriptionCalls.isEmpty() shouldBe true
            // 400 ms later we are still inside the 1 s wait
            r.tick()
            r.tick()
            r.liveKit.subscriptionCalls.isEmpty() shouldBe true
            r.now += 1_500
            r.tick()
            r.liveKit.subscriptionCalls.any { it.identity == a.toString() && it.subscribe } shouldBe true
        }

        test("a failing listing backs the session off and it recovers afterwards") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.connect(room, b, mic = true)
            r.liveKit.failListParticipantsWith = LiveKitAdminException(message = "down", httpStatus = 503)
            r.tick()
            r.stats.totals().listingFailures shouldBe 1L
            r.liveKit.failListParticipantsWith = null
            r.tick() // 200 ms: still waiting (400 ms)
            r.liveKit.subscriptionCalls.isEmpty() shouldBe true
            r.now += 1_000
            r.tick()
            r.liveKit.subscriptionCalls.isNotEmpty() shouldBe true
        }

        test("five failures in a row of one listener remove it from the room (fail closed) and drop what was believed") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.connect(room, b, mic = true)
            r.liveKit.failUpdateSubscriptionsWith = { LiveKitAdminException(message = "boom", httpStatus = 500) }
            repeat(5) { r.tick(advanceMs = 11_000) }
            r.liveKit.removed shouldContain (room to a.toString())
            r.stats.totals().forcedRemovals shouldBe 1L
            r.planner.believedCount(session = r.session, listener = a.toString()) shouldBe 0
            r.liveKit.removed shouldNotContain (room to b.toString())
        }

        test("somebody who sits down is removed in the same tick, also without a listing") {
            val r = Rig(listEveryTicks = 1_000)
            val a = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.tick()
            r.liveKit.removed.isEmpty() shouldBe true
            r.seated += a
            r.tick()
            r.liveKit.removed shouldContain (room to a.toString())
        }

        test("a blocked person and one who left the map are removed immediately too") {
            val r = Rig(listEveryTicks = 1_000)
            val blocked = r.walker()
            val ok = r.walker()
            val room = r.activate()
            r.connect(room, blocked)
            r.connect(room, ok)
            r.tick()
            r.moderation.block(sessionRoomId = r.session, memberId = blocked)
            r.tick()
            r.liveKit.removed shouldContain (room to blocked.toString())
            r.liveKit.removed shouldNotContain (room to ok.toString())
        }

        test("a newcomer without a roster entry forces a listing: the first subscription comes within two ticks") {
            val r = Rig(listEveryTicks = 1_000)
            val a = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.tick()
            val b = r.walker()
            r.connect(room, b, mic = true)
            r.tick(advanceMs = 400)
            r.tick(advanceMs = 400)
            r.liveKit.subscriptionCalls.any { it.identity == a.toString() && it.subscribe } shouldBe true
        }

        test("race: an activation while an UpdateSubscriptions is suspended does not confirm into the new generation") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val oldRoom = r.activate()
            r.connect(oldRoom, a)
            r.connect(oldRoom, b, mic = true)
            val gate = CompletableDeferred<Unit>()
            r.liveKit.updateSubscriptionsGate = gate
            coroutineScope {
                val job = launch(Dispatchers.Default) { r.coordinator.tick() }
                while (r.liveKit.gateWaiters.get() == 0) delay(10)
                val newRoom = r.activate()
                (newRoom != oldRoom) shouldBe true
                gate.complete(Unit)
                job.join()
                r.planner.totalBelieved(r.session) shouldBe 0
                r.liveKit.subscriptionCalls.none { it.room == newRoom } shouldBe true
            }
        }

        test("race: switching off while a listing is suspended leaves no call and no believed state") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.connect(room, b, mic = true)
            val gate = CompletableDeferred<Unit>()
            r.liveKit.listParticipantsGate = gate
            coroutineScope {
                val job = launch(Dispatchers.Default) { r.coordinator.tick() }
                while (r.liveKit.gateWaiters.get() == 0) delay(10)
                r.coordinator.deactivateAndDelete(sessionRoomId = r.session)
                gate.complete(Unit)
                job.join()
            }
            r.liveKit.subscriptionCalls.isEmpty() shouldBe true
            r.planner.totalBelieved(r.session) shouldBe 0
            r.liveKit.deletedRooms shouldContain room
            r.liveKit.listParticipantsGate = null
            r.tick() // the session is off: nothing happens
            r.liveKit.subscriptionCalls.isEmpty() shouldBe true
        }

        test("a rejoin with a new participant sid between two ticks resets the planner state and subscribes afresh") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.connect(room, b, mic = true)
            r.tick(advanceMs = 500)
            r.planner.believedCount(session = r.session, listener = a.toString()) shouldBe 1
            // a leaves and comes back (a new sid in LiveKit): the roster of the next listing carries it as a new participant
            r.liveKit.forgetParticipant(room = room, identity = a.toString())
            r.liveKit.subscribed.remove(room to a.toString())
            r.tick(advanceMs = 500)
            r.connect(room, a)
            r.tick(advanceMs = 500)
            r.tick(advanceMs = 500)
            r.liveKit.subscribed[room to a.toString()]?.contains("TR_$b") shouldBe true
        }

        test("moderation off during operation: the room is deleted, planner and backoff are empty, nothing is sent afterwards") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.connect(room, b, mic = true)
            r.tick(advanceMs = 500)
            r.planner.totalBelieved(r.session) shouldBe 1
            r.coordinator.deactivateAndDelete(sessionRoomId = r.session, fadeGraceMs = 20)
            r.liveKit.deletedRooms shouldContain room
            r.planner.totalBelieved(r.session) shouldBe 0
            val before = r.liveKit.subscriptionCalls.size
            r.tick(advanceMs = 500)
            r.liveKit.subscriptionCalls.size shouldBe before
        }

        test("the pause mode ends: a new activation opens a NEW empty room and takes over no subscription") {
            val r = Rig()
            val a = r.walker()
            val b = r.walker()
            val first = r.activate()
            r.connect(first, a)
            r.connect(first, b, mic = true)
            r.tick(advanceMs = 500)
            r.planner.totalBelieved(r.session) shouldBe 1
            r.coordinator.deactivateAndDelete(sessionRoomId = r.session)
            val second = r.activate()
            (second != first) shouldBe true
            r.planner.totalBelieved(r.session) shouldBe 0
            r.liveKit.isConnected(room = second, identity = a.toString()) shouldBe false
            r.liveKit.isConnected(room = second, identity = b.toString()) shouldBe false
        }

        test("restart: orphaned proximity rooms are swept before the first tick, the new activation is built from the map alone") {
            val r = Rig()
            val orphan = "${EncounterProximityState.ROOM_PREFIX}oldrun"
            r.liveKit.createRoom(name = orphan, maxParticipants = 25, emptyTimeoutSeconds = 60)
            r.liveKit.connect(room = orphan, identity = Uuid.random().toString())
            r.coordinator.start()
            var waited = 0
            while (orphan !in r.liveKit.deletedRooms && waited < 100) {
                delay(50)
                waited++
            }
            r.coordinator.stop()
            r.liveKit.deletedRooms shouldContain orphan
            r.planner.totalBelieved(r.session) shouldBe 0
            r.state.all().isEmpty() shouldBe true
        }

        test("a hanging LiveKit call times out and a second session is still served in the same tick") {
            val r = Rig(callTimeoutMs = 150L)
            val a = r.walker()
            val b = r.walker()
            val room1 = r.activate()
            r.connect(room1, a)
            r.connect(room1, b, mic = true)
            val space2 = Uuid.random()
            val session2 = Uuid.random()
            val c = r.walker(onSpace = space2, onSession = session2)
            val d = r.walker(onSpace = space2, onSession = session2)
            val room2 = r.activate(onSession = session2, mainRoom = "main2")
            r.connect(room2, c)
            r.connect(room2, d, mic = true)
            r.liveKit.updateSubscriptionsGate = CompletableDeferred()
            r.liveKit.updateSubscriptionsGateRoom = room1
            r.tick()
            r.stats.totals().failedCalls shouldBe 1L
            r.liveKit.subscriptionCalls.any { it.room == room2 && it.subscribe } shouldBe true
            r.liveKit.subscriptionCalls.none { it.room == room1 } shouldBe true
        }

        test("the removal of the ineligible runs inside the tick budget: out of time, the rest waits for the next tick") {
            val r = Rig(tickBudgetMs = 1_000L)
            val room = r.activate()
            val listener = r.walker()
            r.connect(room, listener)
            val strangers = List(6) { Uuid.random().toString() }
            strangers.forEach { r.liveKit.connect(room = room, identity = it) }
            // every removal "takes" 400 ms on the controlled clock
            r.liveKit.onRemoveParticipant = { r.now += 400 }
            r.coordinator.tick()
            r.liveKit.removed.size shouldBe 3
            r.stats.totals().budgetExhausted shouldBe 1L
            r.liveKit.onRemoveParticipant = null
            r.tick()
            r.tick()
            val removedIds = r.liveKit.removed.map { it.second }
            removedIds.toSet() shouldBe strangers.toSet()
        }

        test("deleting a room and sweeping orphans have a timeout: a hanging LiveKit does not hold the caller") {
            val r = Rig(callTimeoutMs = 150L)
            val room = r.activate()
            r.liveKit.deleteRoomGate = CompletableDeferred()
            r.coordinator.deleteRoom(room) // returns after the timeout instead of hanging
            r.liveKit.deletedRooms.isEmpty() shouldBe true
            r.liveKit.deleteRoomGate = null
            r.liveKit.listRoomsGate = CompletableDeferred()
            r.coordinator.sweepOrphans() // returns after the timeout instead of hanging
            r.liveKit.listRoomsGate = null
        }

        test("switching off clears the state first: a failing announcement still leaves the function off and the room is deleted") {
            val r = Rig()
            val a = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.liveKit.sendDataToThrows = IllegalStateException("simulated")
            var stateAtAnnounce: Boolean? = null
            r.coordinator.deactivateAndDelete(
                sessionRoomId = r.session,
                announce = {
                    stateAtAnnounce = r.state.activeOf(r.session) == null
                    r.liveKit.sendDataTo(room = "main", topic = "t", payload = ByteArray(0), destinationIdentities = emptyList())
                },
            )
            stateAtAnnounce shouldBe true
            r.state.activeOf(r.session) shouldBe null
            r.liveKit.deletedRooms shouldContain room
        }

        test("a session that stays unreachable is switched OFF after the give-up time, announced, and never switches itself back on") {
            val r = Rig(giveUpMs = 5_000L)
            val a = r.walker()
            r.activate()
            val epoch = r.state.activeOf(r.session)!!.epoch
            r.connect(r.state.activeOf(r.session)!!.livekitRoom, a)
            r.liveKit.failListParticipantsWith = LiveKitAdminException(message = "down", httpStatus = 503)
            repeat(20) { r.tick(advanceMs = 1_000) }
            r.state.activeOf(r.session) shouldBe null
            r.stats.totals().autoDeactivations shouldBe 1L
            val packet = r.liveKit.sentDataTo.map { encounterProximityPacket(fromParticipant = false, payload = it.payload) }
            packet.map { it?.copy(generation = 0) } shouldContain EncounterProximityStateDto(active = false, epoch = epoch)
            r.liveKit.failListParticipantsWith = null
            repeat(10) { r.tick(advanceMs = 1_000) }
            r.state.activeOf(r.session) shouldBe null
        }

        test("somebody who may no longer listen but cannot be removed for good: the session is switched OFF after the give-up time") {
            val r = Rig(giveUpMs = 5_000L)
            val a = r.walker()
            val b = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.connect(room, b)
            r.tick()
            // b sits down at a table: no longer eligible, but LiveKit cannot remove it (a 500 forever)
            r.seated += b
            r.liveKit.failRemoveParticipant = true
            repeat(200) { r.tick(advanceMs = 1_000) }
            r.state.activeOf(r.session) shouldBe null
            r.stats.totals().autoDeactivations shouldBe 1L
        }

        test("a quick recovery is not an auto switch-off") {
            val r = Rig(giveUpMs = 5_000L)
            val a = r.walker()
            val room = r.activate()
            r.connect(room, a)
            r.liveKit.failListParticipantsWith = LiveKitAdminException(message = "down", httpStatus = 503)
            repeat(3) { r.tick(advanceMs = 1_000) }
            r.liveKit.failListParticipantsWith = null
            repeat(20) { r.tick(advanceMs = 1_000) }
            r.state.activeOf(r.session)?.livekitRoom shouldBe room
            r.stats.totals().autoDeactivations shouldBe 0L
        }

        test("simulation 25 listeners x 8 sources for 120 s: the bounds hold and everybody hears quickly") {
            val r = Rig()
            val room: String
            val members = (1..25).map { r.walker() }
            room = r.activate()
            members.forEach { r.connect(room, it, mic = true) }
            val firstSub = HashMap<String, Int>()
            val perSecond = ArrayList<Int>()
            var windowCalls = 0
            repeat(600) { tickNo ->
                val before = r.liveKit.subscriptionCalls.size
                r.tick(advanceMs = 200)
                windowCalls += r.liveKit.subscriptionCalls.size - before
                if (tickNo % 5 == 4) {
                    perSecond += windowCalls
                    windowCalls = 0
                }
                members.forEach { m ->
                    val subs = r.liveKit.subscribed[room to m.toString()].orEmpty()
                    (subs.size <= 8) shouldBe true
                    if (subs.isNotEmpty()) firstSub.putIfAbsent(m.toString(), tickNo)
                }
                (r.planner.totalBelieved(r.session) <= 200) shouldBe true
            }
            // 20 calls per second per session (the first bucket may hold one second more)
            (perSecond.sum() <= 20 + 20 * 120) shouldBe true
            (perSecond.drop(2).max() <= 25) shouldBe true
            val latest = firstSub.values.sorted()
            (latest.size >= 20) shouldBe true
            (latest[(latest.size * 95 / 100).coerceAtMost(latest.size - 1)] <= 15) shouldBe true
            r.stats.totals().subscribeCalls shouldBe
                r.liveKit.subscriptionCalls
                    .count { it.subscribe }
                    .toLong()
        }

        test("the stats line has numbers only and no forbidden word") {
            val s = EncounterProximityStats()
            s.subscriptionCall(true)
            s.rateLimited()
            s.ineligibleRemoval()
            s.budgetExhausted()
            s.autoDeactivated()
            val line = EncounterProximityCoordinator.statsLine(s.snapshotAndReset())
            listOf("room", "Room", "identity", "member", "track", "uuid").forEach { line shouldNotContain it }
            line.startsWith("encounter proximity stats (60 s): sessions=") shouldBe true
            line.contains("subscribeCalls=1") shouldBe true
            line.contains("rateLimited=1") shouldBe true
            line.contains("ineligibleRemovals=1") shouldBe true
            line.contains("budgetExhausted=1") shouldBe true
            line.contains("autoDeactivations=1") shouldBe true
            s.snapshotAndReset().subscribeCalls shouldBe 0L
            s.totals().subscribeCalls shouldBe 1L
        }
    })
