package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import network.lapis.cloud.shared.domain.EncounterKnockStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** Welle V1.9.366 -- the memory-only knock state: lifetimes, cooldown, caps, anti-spoofing, single-use grants, cleanup, a concurrent answer race. */
class EncounterKnockStateTest :
    FunSpec({
        val session = Uuid.random()

        class Rig {
            var offset: Duration = Duration.ZERO
            val state = EncounterKnockState(clock = { Instant.parse("2026-12-11T10:00:00Z") + offset })

            fun pending(
                who: Uuid,
                table: Int = 0,
            ): Uuid =
                state
                    .knock(
                        sessionRoomId = session,
                        requesterId = who,
                        table = table,
                    ).shouldBeInstanceOf<EncounterKnockState.KnockOutcome.Pending>()
                    .requestId
        }

        test("a request lives 60 s, then it is closed for the requester exactly like a refusal") {
            val rig = Rig()
            val who = Uuid.random()
            rig.pending(who)
            rig.state.own(sessionRoomId = session, requesterId = who).status shouldBe EncounterKnockStatus.PENDING
            rig.offset = 59.seconds
            rig.state.own(sessionRoomId = session, requesterId = who).status shouldBe EncounterKnockStatus.PENDING
            rig.offset = 61.seconds
            rig.state.own(sessionRoomId = session, requesterId = who).status shouldBe EncounterKnockStatus.CLOSED
            rig.state.incoming(sessionRoomId = session, table = 0) shouldBe emptyList()
        }

        test("a grant lives 30 s and is single use") {
            val rig = Rig()
            val who = Uuid.random()
            val id = rig.pending(who)
            rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 0, accept = true) shouldBe
                EncounterKnockState.AnswerOutcome.Granted
            rig.state.own(sessionRoomId = session, requesterId = who).status shouldBe EncounterKnockStatus.GRANTED
            rig.state.consumeGrant(sessionRoomId = session, requesterId = who, table = 0) shouldBe true
            rig.state.consumeGrant(sessionRoomId = session, requesterId = who, table = 0) shouldBe false
            rig.state.own(sessionRoomId = session, requesterId = who).status shouldBe EncounterKnockStatus.NONE

            val other = Uuid.random()
            val id2 = rig.pending(other, table = 1)
            rig.state.answer(sessionRoomId = session, requestId = id2, responderTable = 1, accept = true)
            rig.offset = 31.seconds
            rig.state.consumeGrant(sessionRoomId = session, requesterId = other, table = 1) shouldBe false
        }

        test("a grant for another table is refused and gone afterwards (fail closed)") {
            val rig = Rig()
            val who = Uuid.random()
            val id = rig.pending(who, table = 2)
            rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 2, accept = true)
            rig.state.consumeGrant(sessionRoomId = session, requesterId = who, table = 3) shouldBe false
            rig.state.consumeGrant(sessionRoomId = session, requesterId = who, table = 2) shouldBe false
        }

        test("the cooldown of 30 s counts from the start and also holds after a withdrawal") {
            val rig = Rig()
            val who = Uuid.random()
            rig.pending(who)
            rig.state.withdraw(sessionRoomId = session, requesterId = who)
            rig.state.own(sessionRoomId = session, requesterId = who).status shouldBe EncounterKnockStatus.NONE
            rig.offset = 10.seconds
            val cooldown =
                rig.state
                    .knock(
                        sessionRoomId = session,
                        requesterId = who,
                        table = 0,
                    ).shouldBeInstanceOf<EncounterKnockState.KnockOutcome.Cooldown>()
            cooldown.retryAfter shouldBe 20.seconds
            rig.offset = 31.seconds
            rig.state
                .knock(
                    sessionRoomId = session,
                    requesterId = who,
                    table = 0,
                ).shouldBeInstanceOf<EncounterKnockState.KnockOutcome.Pending>()
        }

        test("a declined request shows CLOSED with the cooldown left; the first answer wins") {
            val rig = Rig()
            val who = Uuid.random()
            val id = rig.pending(who)
            rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 0, accept = false) shouldBe
                EncounterKnockState.AnswerOutcome.Declined
            rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 0, accept = true) shouldBe
                EncounterKnockState.AnswerOutcome.AlreadyAnswered
            val own = rig.state.own(sessionRoomId = session, requesterId = who)
            own.status shouldBe EncounterKnockStatus.CLOSED
            own.retryAfter shouldBe 30.seconds
            rig.state.consumeGrant(sessionRoomId = session, requesterId = who, table = 0) shouldBe false
        }

        test("at most 3 open requests per table and 1 per person") {
            val rig = Rig()
            val people = List(4) { Uuid.random() }
            people.take(3).forEach { rig.pending(it) }
            rig.state.knock(sessionRoomId = session, requesterId = people[3], table = 0) shouldBe EncounterKnockState.KnockOutcome.TableBusy
            rig.state.knock(sessionRoomId = session, requesterId = people[0], table = 1) shouldBe EncounterKnockState.KnockOutcome.Busy
            rig.pending(people[3], table = 1)
        }

        test("the bounded state reports Full instead of growing without limit") {
            val rig = Rig()
            var full = false
            repeat(EncounterKnockState.MAX_TRACKED + 5) { i ->
                // 3 requests per table, many tables; every request also leaves a cooldown entry
                if (rig.state.knock(sessionRoomId = session, requesterId = Uuid.random(), table = i / 3) ==
                    EncounterKnockState.KnockOutcome.Full
                ) {
                    full = true
                }
            }
            full shouldBe true
            // an expired state makes room again
            rig.offset = 200.seconds
            rig.state
                .knock(
                    sessionRoomId = session,
                    requesterId = Uuid.random(),
                    table = 0,
                ).shouldBeInstanceOf<EncounterKnockState.KnockOutcome.Pending>()
        }

        test("the number of tracked sessions is bounded") {
            val state = EncounterKnockState()
            repeat(EncounterKnockState.MAX_SESSIONS) { state.knock(sessionRoomId = Uuid.random(), requesterId = Uuid.random(), table = 0) }
            state.knock(sessionRoomId = Uuid.random(), requesterId = Uuid.random(), table = 0) shouldBe
                EncounterKnockState.KnockOutcome.Full
        }

        test("a foreign, unknown or expired request id is always GONE; nobody at another table can answer") {
            val rig = Rig()
            val who = Uuid.random()
            val id = rig.pending(who, table = 0)
            rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 1, accept = true) shouldBe
                EncounterKnockState.AnswerOutcome.Gone
            rig.state.answer(sessionRoomId = session, requestId = Uuid.random(), responderTable = 0, accept = true) shouldBe
                EncounterKnockState.AnswerOutcome.Gone
            rig.state.answer(sessionRoomId = Uuid.random(), requestId = id, responderTable = 0, accept = true) shouldBe
                EncounterKnockState.AnswerOutcome.Gone
            // the failed attempts changed nothing
            rig.state.own(sessionRoomId = session, requesterId = who).status shouldBe EncounterKnockStatus.PENDING
            rig.offset = 70.seconds
            rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 0, accept = true) shouldBe
                EncounterKnockState.AnswerOutcome.Gone
        }

        test("clear, closeTable, forgetMember, retainOnly and expire drop what they should") {
            val rig = Rig()
            val a = Uuid.random()
            val b = Uuid.random()
            val c = Uuid.random()
            rig.pending(a, table = 0)
            rig.pending(b, table = 1)
            rig.state.closeTable(sessionRoomId = session, table = 0)
            rig.state.own(sessionRoomId = session, requesterId = a).status shouldBe EncounterKnockStatus.NONE
            rig.state.own(sessionRoomId = session, requesterId = b).status shouldBe EncounterKnockStatus.PENDING
            rig.state.forgetMember(sessionRoomId = session, memberId = b)
            rig.state.own(sessionRoomId = session, requesterId = b).status shouldBe EncounterKnockStatus.NONE
            // forgetting does NOT lift the cooldown (a seat change or a re-entry must not allow flooding a table with requests)
            rig.state
                .knock(sessionRoomId = session, requesterId = b, table = 1)
                .shouldBeInstanceOf<EncounterKnockState.KnockOutcome.Cooldown>()
            rig.pending(c, table = 2)
            rig.state.retainOnly(setOf(Uuid.random()))
            rig.state.trackedSessions() shouldBe 0
            rig.pending(c, table = 2)
            rig.state.clear(session)
            rig.state.trackedSessions() shouldBe 0
            rig.pending(c, table = 2)
            rig.offset = 500.seconds
            rig.state.expire()
            rig.state.trackedSessions() shouldBe 0
        }

        test("a declined request, then a seat change: the cooldown holds until it expires by itself") {
            val rig = Rig()
            val a = Uuid.random()
            val id = rig.pending(a, table = 2)
            rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 2, accept = false)
            rig.state.forgetMember(sessionRoomId = session, memberId = a)
            rig.state
                .knock(sessionRoomId = session, requesterId = a, table = 2)
                .shouldBeInstanceOf<EncounterKnockState.KnockOutcome.Cooldown>()
            rig.offset = 31.seconds
            rig.pending(a, table = 2)
        }

        test("a request is only listed with the initials source for the table it is for") {
            val rig = Rig()
            val a = Uuid.random()
            val id = rig.pending(a, table = 4)
            rig.state
                .incoming(sessionRoomId = session, table = 4)
                .single()
                .requestId shouldBe id
            rig.state
                .incoming(sessionRoomId = session, table = 4)
                .single()
                .requesterId shouldBe a
            rig.state.incoming(sessionRoomId = session, table = 3) shouldBe emptyList()
        }

        test("two threads answering the same request at once produce exactly one grant") {
            repeat(20) {
                val rig = Rig()
                val who = Uuid.random()
                val id = rig.pending(who)
                val pool = Executors.newFixedThreadPool(2)
                val start = CountDownLatch(1)
                val granted = AtomicInteger()
                val rest = AtomicInteger()
                val futures =
                    listOf(true, true).map { accept ->
                        pool.submit {
                            start.await()
                            when (rig.state.answer(sessionRoomId = session, requestId = id, responderTable = 0, accept = accept)) {
                                EncounterKnockState.AnswerOutcome.Granted -> granted.incrementAndGet()
                                else -> rest.incrementAndGet()
                            }
                        }
                    }
                start.countDown()
                futures.forEach { it.get() }
                pool.shutdown()
                granted.get() shouldBe 1
                rest.get() shouldBe 1
                rig.state.consumeGrant(sessionRoomId = session, requesterId = who, table = 0) shouldBe true
                rig.state.consumeGrant(sessionRoomId = session, requesterId = who, table = 0) shouldBe false
            }
        }
    })
