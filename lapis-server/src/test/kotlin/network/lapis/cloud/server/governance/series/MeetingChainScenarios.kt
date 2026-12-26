package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.session.ProtocolApprovalItems
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.rpc.MeetingSeriesService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInput
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MeetingUpdateInput
import network.lapis.cloud.shared.domain.NextMeetingItemInput
import network.lapis.cloud.shared.domain.NextMeetingOutcome
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * V1.9.386 -- the Sitzungskette: the "previous Sitzung" of `createMeeting` (validation, audit, rollback, race), the approval item that follows the
 * chain, the "next meeting" decision, the order on rescheduling and the chain links of `getMeetingDetail`; on H2 and on PostgreSQL.
 */
abstract class MeetingChainScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = SessionFixture()
        val now = LocalDateTime(2026, 12, 1, 12, 0)

        lateinit var board: CurrentMember
        lateinit var plain: CurrentMember
        beforeSpec {
            db.activate()
            transaction { MeetingSeriesSwitch.set(true) }
            board = fx.newMember(role = AccountRole.BOARD)
            plain = fx.newMember()
        }
        installLaneGuards(db = db)
        afterSpec {
            transaction { MeetingSeriesSwitch.set(false) }
            fx.trackAllMeetings()
            fx.cleanup()
            db.deactivate()
        }

        fun series(who: CurrentMember) =
            MeetingSeriesService(
                memberSource = { who },
                rateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
                clock = { now },
            )

        fun meeting(
            committee: Uuid,
            at: LocalDateTime,
            status: MeetingStatus = MeetingStatus.PLANNED,
        ): Uuid = fx.newMeeting(committee = committee, status = status, at = at).first

        fun create(
            who: CurrentMember,
            committee: Uuid,
            at: LocalDateTime,
            previous: Uuid? = null,
            otherBusiness: Boolean = false,
            next: LocalDateTime? = null,
            rawPrevious: String? = previous?.toString(),
        ): Result<MeetingDto> =
            governanceRpc(who = who) {
                it.createMeeting(
                    MeetingInput(
                        committeeId = committee.toString(),
                        title = "Kettensitzung",
                        scheduledAt = at,
                        location = null,
                        format = MeetingFormat.ONLINE,
                        previousMeetingId = rawPrevious,
                        addOtherBusinessItem = otherBusiness,
                        nextMeetingProposedAt = next,
                    ),
                )
            }

        val d = { month: Int, day: Int -> LocalDateTime(2030, month, day, 19, 0) }

        test("a new Sitzung with a previous Sitzung is chained, audited with the link, and its agenda is [next meeting, Sonstiges]") {
            val committee = fx.newCommittee()
            val previous = meeting(committee, d(1, 10))
            val created = create(board, committee, d(2, 1), previous = previous, otherBusiness = true, next = d(3, 1)).getOrThrow()
            fx.meetingIds += Uuid.parse(created.id)
            val id = Uuid.parse(created.id)
            created.previousMeetingId shouldBe previous.toString()
            kindsOf(id) shouldContainExactly listOf(AgendaItemKind.NEXT_MEETING, AgendaItemKind.OTHER_BUSINESS)
            val audit = transactionAudit(id)
            audit shouldContain "\"previousMeetingId\":\"$previous\""
            val detailNew = governanceRpc(who = board) { it.getMeetingDetail(created.id) }.getOrThrow()
            detailNew.previousMeeting.shouldNotBeNull().id shouldBe previous.toString()
            detailNew.nextMeeting.shouldBeNull()
            val detailOld = governanceRpc(who = board) { it.getMeetingDetail(previous.toString()) }.getOrThrow()
            detailOld.nextMeeting.shouldNotBeNull().id shouldBe created.id
            detailOld.previousMeeting.shouldBeNull()
        }

        test("without the new fields nothing changes: no previous Sitzung, no extra items") {
            val committee = fx.newCommittee()
            val created = create(board, committee, d(2, 1)).getOrThrow()
            fx.meetingIds += Uuid.parse(created.id)
            created.previousMeetingId.shouldBeNull()
            agendaOf(Uuid.parse(created.id)) shouldHaveSize 0
        }

        test("a previous Sitzung is refused: other committee, unknown, not earlier, cancelled, already taken; a MEMBER is forbidden") {
            val a = fx.newCommittee()
            val b = fx.newCommittee()
            val chair =
                fx.newMember().also {
                    fx.seat(
                        member = it,
                        committee = a,
                        role = network.lapis.cloud.shared.domain.CommitteeRole.CHAIR,
                    )
                }
            val inB = meeting(b, d(1, 10))
            // The board may record for both committees: a plain conflict.
            create(board, a, d(2, 1), previous = inB).exceptionOrNull().shouldBeInstanceOf<FormRefusalException>().code shouldBe
                "PREVIOUS_MEETING_NOT_ELIGIBLE"
            // The chair of A has no right on B: the Sitzung is "not found" (no oracle).
            create(chair, a, d(2, 1), previous = inB).exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
            create(board, a, d(2, 1), previous = Uuid.random()).exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
            create(board, a, d(2, 1), rawPrevious = "kein-uuid").exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
            val p = meeting(a, d(1, 10))
            create(board, a, d(1, 10), previous = p).exceptionOrNull().shouldBeInstanceOf<FormRefusalException>().code shouldBe
                "PREVIOUS_MEETING_NOT_ELIGIBLE"
            create(board, a, d(1, 5), previous = p).exceptionOrNull().shouldBeInstanceOf<FormRefusalException>().code shouldBe
                "PREVIOUS_MEETING_NOT_ELIGIBLE"
            val cancelled = meeting(a, d(1, 11), status = MeetingStatus.CANCELLED)
            create(board, a, d(2, 1), previous = cancelled).exceptionOrNull().shouldBeInstanceOf<FormRefusalException>().code shouldBe
                "PREVIOUS_MEETING_NOT_ELIGIBLE"
            create(plain, a, d(2, 1), previous = p).exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            val first = create(board, a, d(2, 1), previous = p).getOrThrow()
            fx.meetingIds += Uuid.parse(first.id)
            create(board, a, d(2, 8), previous = p).exceptionOrNull().shouldBeInstanceOf<FormRefusalException>().code shouldBe
                "PREVIOUS_MEETING_NOT_ELIGIBLE"
            // A predecessor whose only successor was cancelled is free again.
            fx.setStatus(meetingId = Uuid.parse(first.id), status = MeetingStatus.CANCELLED)
            val again = create(board, a, d(2, 8), previous = p).getOrThrow()
            fx.meetingIds += Uuid.parse(again.id)
            again.previousMeetingId shouldBe p.toString()
        }

        test("a cycle in the stored chain is refused") {
            val a = fx.newCommittee()
            val x = meeting(a, d(1, 10))
            val y = meeting(a, d(1, 11), status = MeetingStatus.CANCELLED)
            setPrevious(meeting = x, previous = y)
            setPrevious(meeting = y, previous = x)
            val result = create(board, a, d(3, 1), previous = x)
            result.exceptionOrNull().shouldBeInstanceOf<ConflictException>().message shouldContain "Zyklus"
        }

        test("a failure after the insert leaves nothing behind: the proposed date lies in the past") {
            val a = fx.newCommittee()
            val p = meeting(a, LocalDateTime(2019, 1, 1, 10, 0))
            val before = transaction { MeetingTable.selectAll().where { MeetingTable.committeeId eq a }.count() }
            val result =
                create(
                    board,
                    a,
                    LocalDateTime(2020, 1, 1, 10, 0),
                    previous = p,
                    otherBusiness = true,
                    next = LocalDateTime(2020, 2, 1, 10, 0),
                )
            result.exceptionOrNull().shouldBeInstanceOf<BadRequestException>()
            transaction { MeetingTable.selectAll().where { MeetingTable.committeeId eq a }.count() } shouldBe before
            // A proposed date that is not after this Sitzung is refused before anything is written.
            create(
                board,
                a,
                d(2, 1),
                previous = null,
                next = d(1, 1),
            ).exceptionOrNull().shouldBeInstanceOf<FormRefusalException>().code shouldBe
                "NEXT_MEETING_NOT_AFTER"
        }

        test("two creators naming the same previous Sitzung: exactly one wins") {
            if (!db.isPostgres) return@test
            val a = fx.newCommittee()
            val p = meeting(a, d(1, 10))
            val pool = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            val results =
                (1..2).map { n ->
                    pool.submit<Result<MeetingDto>> {
                        start.await()
                        create(board, a, d(2, n), previous = p)
                    }
                }
            start.countDown()
            val all = results.map { it.get(60, TimeUnit.SECONDS) }
            pool.shutdown()
            all.count { it.isSuccess } shouldBe 1
            all.count { it.exceptionOrNull() is FormRefusalException } shouldBe 1
            all.filter { it.isSuccess }.forEach { fx.meetingIds += Uuid.parse(it.getOrThrow().id) }
        }

        test("the approval item follows the chain: the named previous Sitzung first, an older waiting Protokoll as fallback") {
            val a = fx.newCommittee()
            val older = meeting(a, d(1, 10))
            val newer = meeting(a, d(1, 20))
            confirmedProtocol(meeting = older, by = board)
            confirmedProtocol(meeting = newer, by = board)
            // Without a chain the newest confirmed Protokoll would be offered; with the chain it is the named one.
            val created = create(board, a, d(2, 1), previous = older).getOrThrow()
            fx.meetingIds += Uuid.parse(created.id)
            approvalSourceOf(Uuid.parse(created.id)) shouldBe older
            // A previous Sitzung without a confirmed Protokoll falls back to the waiting Protokoll of an OLDER Sitzung.
            val bare = meeting(a, d(3, 1))
            val second = create(board, a, d(4, 1), previous = bare).getOrThrow()
            fx.meetingIds += Uuid.parse(second.id)
            approvalSourceOf(Uuid.parse(second.id)) shouldBe newer
            // No Protokoll is offered twice: nothing older is waiting any more.
            val third = create(board, a, d(5, 1), previous = newer).getOrThrow()
            fx.meetingIds += Uuid.parse(third.id)
            approvalSourceOf(Uuid.parse(third.id)).shouldBeNull()
            transaction {
                ProtocolApprovalItems.onMeetingCreatedWithPredecessor(newMeetingId = Uuid.parse(third.id), predecessorId = older)
            } shouldHaveSize 0
        }

        test("a Protokoll that was confirmed after its chained successor was opened still reaches a later Sitzung of the chain") {
            val a = fx.newCommittee()
            val l1 = meeting(a, d(1, 1))
            val l2 = create(board, a, d(2, 1), previous = l1).getOrThrow().id.let { Uuid.parse(it) }
            fx.meetingIds += l2
            transaction { MeetingTable.update({ MeetingTable.id eq l2 }) { it[openedAt] = now } }
            confirmedProtocol(meeting = l1, by = board)
            transaction { ProtocolApprovalItems.onConfirmed(l1) } shouldHaveSize 0
            val l3 = create(board, a, d(3, 1), previous = l2).getOrThrow().id.let { Uuid.parse(it) }
            fx.meetingIds += l3
            approvalSourceOf(l3) shouldBe l1
        }

        test("a Protokoll confirmed later goes to the chained successor, not to an earlier unchained Sitzung") {
            val a = fx.newCommittee()
            val p = meeting(a, d(1, 10))
            val unchained = meeting(a, d(2, 1))
            val successor = create(board, a, d(3, 1), previous = p).getOrThrow()
            fx.meetingIds += Uuid.parse(successor.id)
            approvalSourceOf(Uuid.parse(successor.id)).shouldBeNull()
            confirmedProtocol(meeting = p, by = board)
            transaction { ProtocolApprovalItems.onConfirmed(p) } shouldHaveSize 1
            approvalSourceOf(Uuid.parse(successor.id)) shouldBe p
            approvalSourceOf(unchained).shouldBeNull()
        }

        test("the heuristic leaves the slot of a Sitzung alone that waits for the Protokoll of its own live predecessor") {
            val a = fx.newCommittee()
            val pEarly = meeting(a, d(1, 1))
            val q = meeting(a, LocalDateTime(2029, 12, 1, 19, 0))
            val reserved = meeting(a, d(2, 1))
            setPrevious(meeting = reserved, previous = q)
            val free = meeting(a, d(3, 1))
            confirmedProtocol(meeting = pEarly, by = board)
            transaction { ProtocolApprovalItems.onConfirmed(pEarly) } shouldHaveSize 1
            approvalSourceOf(reserved).shouldBeNull()
            approvalSourceOf(free) shouldBe pEarly
        }

        test("in a fully chained committee a late-confirmed Protokoll still gets a slot (the first reserved one) and is not lost") {
            val a = fx.newCommittee()
            val l1 = meeting(a, d(1, 1))
            val l2 = meeting(a, d(2, 1))
            val l3 = meeting(a, d(3, 1))
            val l4 = meeting(a, d(4, 1))
            setPrevious(meeting = l2, previous = l1)
            setPrevious(meeting = l3, previous = l2)
            setPrevious(meeting = l4, previous = l3)
            // L2 has been opened already, so it cannot take the Protokoll of L1 any more.
            transaction { MeetingTable.update({ MeetingTable.id eq l2 }) { it[openedAt] = now } }
            confirmedProtocol(meeting = l1, by = board)
            transaction { ProtocolApprovalItems.onConfirmed(l1) } shouldHaveSize 1
            approvalSourceOf(l3) shouldBe l1
            confirmedProtocol(meeting = l2, by = board)
            transaction { ProtocolApprovalItems.onConfirmed(l2) } shouldHaveSize 1
            approvalSourceOf(l4) shouldBe l2
        }

        test(
            "the next-meeting decision CREATED chains the new Sitzung, appends Sonstiges by the committee default, and the approval item follows later",
        ) {
            val a = fx.newCommittee()
            val m = meeting(a, d(5, 4))
            transaction { MeetingTable.update({ MeetingTable.id eq m }) { it[openedAt] = now } }
            val chair = board
            runBlocking {
                series(
                    chair,
                ).addNextMeetingItem(meetingId = m.toString(), input = NextMeetingItemInput(nextSittingAt = d(8, 1)))
            }
            val item = transaction { AgendaItemTable.selectAll().where { AgendaItemTable.meetingId eq m }.single()[AgendaItemTable.id] }
            val result = runBlocking { series(chair).applyNextMeetingDecision(agendaItemId = item.toString()) }
            result.outcome shouldBe NextMeetingOutcome.CREATED
            val created = Uuid.parse(result.meetingId!!)
            fx.meetingIds += created
            transaction { MeetingTable.selectAll().where { MeetingTable.id eq created }.single()[MeetingTable.previousMeetingId] } shouldBe
                m
            kindsOf(created) shouldContainExactly listOf(AgendaItemKind.OTHER_BUSINESS)
            approvalSourceOf(created).shouldBeNull()
            confirmedProtocol(meeting = m, by = board)
            transaction { ProtocolApprovalItems.onConfirmed(m) } shouldHaveSize 1
            approvalSourceOf(created) shouldBe m
            // The approval item takes position 1, "Sonstiges" moves behind it.
            kindsOf(created) shouldContainExactly listOf(AgendaItemKind.REGULAR, AgendaItemKind.OTHER_BUSINESS)
        }

        test("the next-meeting decision CREATED adds no Sonstiges when the committee switched it off") {
            val a = fx.newCommittee()
            transaction { CommitteeTable.update({ CommitteeTable.id eq a }) { it[otherBusinessDefault] = false } }
            val m = meeting(a, d(5, 4))
            transaction { MeetingTable.update({ MeetingTable.id eq m }) { it[openedAt] = now } }
            runBlocking {
                series(
                    board,
                ).addNextMeetingItem(meetingId = m.toString(), input = NextMeetingItemInput(nextSittingAt = d(8, 1)))
            }
            val item = transaction { AgendaItemTable.selectAll().where { AgendaItemTable.meetingId eq m }.single()[AgendaItemTable.id] }
            val created = Uuid.parse(runBlocking { series(board).applyNextMeetingDecision(item.toString()) }.meetingId!!)
            fx.meetingIds += created
            agendaOf(created) shouldHaveSize 0
        }

        test("the next-meeting decision MOVED prefers the chained successor and refuses to jump over the chain") {
            val a = fx.newCommittee()
            val m = meeting(a, d(5, 4))
            transaction { MeetingTable.update({ MeetingTable.id eq m }) { it[openedAt] = now } }
            val s = meeting(a, d(6, 1))
            setPrevious(meeting = s, previous = m)
            val t = meeting(a, d(6, 15))
            setPrevious(meeting = t, previous = s)
            runBlocking {
                series(
                    board,
                ).addNextMeetingItem(meetingId = m.toString(), input = NextMeetingItemInput(nextSittingAt = d(7, 1)))
            }
            val item = transaction { AgendaItemTable.selectAll().where { AgendaItemTable.meetingId eq m }.single()[AgendaItemTable.id] }
            val refused = runCatching { runBlocking { series(board).applyNextMeetingDecision(item.toString()) } }
            refused.exceptionOrNull().shouldBeInstanceOf<ConflictException>().message shouldContain "zwischen"
            // Moving the successor to a date before the next one is fine.
            setAt(meeting = t, at = d(8, 1))
            val ok = runBlocking { series(board).applyNextMeetingDecision(item.toString()) }
            ok.outcome shouldBe NextMeetingOutcome.MOVED
            ok.meetingId shouldBe s.toString()
        }

        test("rescheduling keeps the chain in order; a cancelled link does not count") {
            val a = fx.newCommittee()
            val p = meeting(a, d(1, 10))
            val s = meeting(a, d(2, 10))
            val n = meeting(a, d(3, 10))
            setPrevious(meeting = s, previous = p)
            setPrevious(meeting = n, previous = s)

            fun update(
                id: Uuid,
                at: LocalDateTime,
            ) = runCatching {
                runBlocking {
                    series(board).updateMeeting(
                        meetingId = id.toString(),
                        input = MeetingUpdateInput(title = "X", scheduledAt = at, format = MeetingFormat.ONLINE),
                    )
                }
            }
            update(s, d(1, 5)).exceptionOrNull().shouldBeInstanceOf<ConflictException>()
            update(s, d(3, 20)).exceptionOrNull().shouldBeInstanceOf<ConflictException>()
            update(s, d(2, 20)).isSuccess shouldBe true
            // A cancelled predecessor and a cancelled successor no longer bound the date.
            fx.setStatus(meetingId = p, status = MeetingStatus.CANCELLED)
            fx.setStatus(meetingId = n, status = MeetingStatus.CANCELLED)
            update(s, d(1, 5)).isSuccess shouldBe true
            update(s, d(3, 20)).isSuccess shouldBe true
        }

        test("listPredecessorCandidates: same committee, earlier, not cancelled, no live successor, newest first, at most 20") {
            val a = fx.newCommittee()
            val other = fx.newCommittee()
            val chair =
                fx.newMember().also {
                    fx.seat(
                        member = it,
                        committee = a,
                        role = network.lapis.cloud.shared.domain.CommitteeRole.CHAIR,
                    )
                }
            val ids = (1..24).map { meeting(a, LocalDateTime(2029, 1, it, 10, 0)) }
            meeting(a, LocalDateTime(2029, 2, 1, 10, 0), status = MeetingStatus.CANCELLED)
            meeting(other, LocalDateTime(2029, 1, 3, 10, 0))
            meeting(a, LocalDateTime(2031, 1, 1, 10, 0)) // later than the asked date
            val taken = meeting(a, LocalDateTime(2029, 3, 1, 10, 0))
            val successor = meeting(a, LocalDateTime(2029, 3, 2, 10, 0))
            setPrevious(meeting = successor, previous = taken)
            val list =
                governanceRpc(
                    who = board,
                ) { it.listPredecessorCandidates(committeeId = a.toString(), scheduledAt = d(1, 1)) }.getOrThrow()
            list shouldHaveSize 20
            list.first().id shouldBe successor.toString()
            list.none { it.id == taken.toString() } shouldBe true
            list.map { it.scheduledAt } shouldBe list.map { it.scheduledAt }.sortedDescending()
            governanceRpc(
                who = chair,
            ) { it.listPredecessorCandidates(committeeId = a.toString(), scheduledAt = d(1, 1)) }.isSuccess shouldBe
                true
            governanceRpc(who = plain) { it.listPredecessorCandidates(committeeId = a.toString(), scheduledAt = d(1, 1)) }
                .exceptionOrNull()
                .shouldBeInstanceOf<ForbiddenException>()
            ids.size shouldBe 24
        }

        test("getMeetingDetail shows chain links only inside the committee, and the earliest live successor of legacy duplicates") {
            val a = fx.newCommittee()
            val b = fx.newCommittee()
            val p = meeting(a, d(1, 10))
            val foreign = meeting(b, d(1, 5))
            val s = meeting(a, d(2, 10))
            setPrevious(meeting = s, previous = foreign)
            governanceRpc(who = board) { it.getMeetingDetail(s.toString()) }.getOrThrow().previousMeeting.shouldBeNull()
            val late = meeting(a, d(4, 1))
            val early = meeting(a, d(3, 1))
            setPrevious(meeting = late, previous = p)
            setPrevious(meeting = early, previous = p)
            governanceRpc(who = board) { it.getMeetingDetail(p.toString()) }
                .getOrThrow()
                .nextMeeting
                .shouldNotBeNull()
                .id shouldBe
                early.toString()
            fx.setStatus(meetingId = early, status = MeetingStatus.CANCELLED)
            governanceRpc(who = board) { it.getMeetingDetail(p.toString()) }
                .getOrThrow()
                .nextMeeting
                .shouldNotBeNull()
                .id shouldBe
                late.toString()
            // The hints: a PLANNED Sitzung without a next-meeting item can get one; a plain member cannot.
            governanceRpc(who = board) { it.getMeetingDetail(p.toString()) }.getOrThrow().canAddNextMeetingItem shouldBe true
            governanceRpc(who = plain) { it.getMeetingDetail(p.toString()) }.getOrThrow().canAddNextMeetingItem shouldBe false
        }
    })

private fun transactionAudit(meeting: Uuid): String =
    SeriesFixture().audits(type = AuditEntityType.MEETING, entityId = meeting).joinToString("\n")
