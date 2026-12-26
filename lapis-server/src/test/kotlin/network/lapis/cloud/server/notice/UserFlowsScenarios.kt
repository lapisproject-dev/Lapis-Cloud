package network.lapis.cloud.server.notice

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import network.lapis.cloud.server.conference.NoOpSecretBallotStreamGuard
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AttendanceTable
import network.lapis.cloud.server.db.generated.ElectionBoardMemberTable
import network.lapis.cloud.server.db.generated.ElectionEligibleVoterTable
import network.lapis.cloud.server.db.generated.ElectionOptionTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.NoticeDeliveryTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.SystemicConsensusEligibleVoterTable
import network.lapis.cloud.server.db.generated.SystemicConsensusOptionTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.governance.deadline.DecisionKind
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.CommitteeSeatFixture
import network.lapis.cloud.server.rpc.ElectionService
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.rpc.RuleCommitteeFixture
import network.lapis.cloud.server.rpc.SystemicConsensusService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AttendanceInput
import network.lapis.cloud.shared.domain.AttendanceStatus
import network.lapis.cloud.shared.domain.ElectionOpenInput
import network.lapis.cloud.shared.domain.ElectionType
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInput
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.SystemicConsensusOpenInput
import network.lapis.cloud.shared.domain.SystemicConsensusOptionInput
import network.lapis.cloud.shared.domain.VoteOpenInput
import network.lapis.cloud.shared.rpc.FormRefusalException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/**
 * V1.9.397 "User flows" -- the typed form refusals, the attendance batch and the "decision opened" throttle, on H2 and PostgreSQL.
 * No mail and no push is sent: only the ledger rows are read and their status set by hand.
 */
abstract class UserFlowsScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = CommitteeSeatFixture()
        val rc = RuleCommitteeFixture(fx)
        lateinit var board: Uuid
        var action: suspend (ApplicationCall) -> String = { "" }

        fun admin() = CurrentMember(memberId = board, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)

        fun switches(on: Boolean) =
            transaction {
                NotificationSwitch.setDecisionNoticesInTx(enabled = on, actor = admin(), now = DbClock.nowLocalDateTime())
            }

        beforeSpec {
            db.activate()
            board = fx.member(role = AccountRole.BOARD, displayName = "Flows Vorstand")
        }
        beforeTest {
            db.assertActive()
            switches(true)
        }
        afterSpec {
            transaction {
                NoticeDeliveryTable.deleteAll()
                NotificationSettingsCleanup.delete(fx.memberIds)
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[decisionNoticesEnabled] = false
                }
                // children of the subjects first: the shared fixture does not know about ballot options and boards
                val elections =
                    ElectionTable.selectAll().where { ElectionTable.meetingId inList rc.meetingIds }.map { it[ElectionTable.id] }
                ElectionOptionTable.deleteWhere { ElectionOptionTable.electionId inList elections }
                ElectionBoardMemberTable.deleteWhere { ElectionBoardMemberTable.electionId inList elections }
                val consensuses =
                    SystemicConsensusTable
                        .selectAll()
                        .where { SystemicConsensusTable.meetingId inList rc.meetingIds }
                        .map { it[SystemicConsensusTable.id] }
                SystemicConsensusOptionTable.deleteWhere { SystemicConsensusOptionTable.systemicConsensusId inList consensuses }
                ElectionEligibleVoterTable.deleteWhere { ElectionEligibleVoterTable.electionId inList elections }
                ElectionTable.deleteWhere { ElectionTable.id inList elections }
                SystemicConsensusEligibleVoterTable.deleteWhere {
                    SystemicConsensusEligibleVoterTable.systemicConsensusId inList consensuses
                }
                SystemicConsensusTable.deleteWhere { SystemicConsensusTable.id inList consensuses }
                AttendanceTable.deleteWhere { AttendanceTable.meetingId inList rc.meetingIds }
            }
            rc.cleanUp()
            fx.cleanUp()
            db.deactivate()
        }

        suspend fun run(
            who: Uuid,
            block: suspend (ApplicationCall) -> String,
        ): String {
            action = block
            var answer = ""
            testApplication {
                application {
                    install(StatusPages) {
                        exception<Throwable> { call, c ->
                            val refusal = (c as? FormRefusalException)?.let { "|${it.code}|${it.field}|${it.row}|${it.message}" }
                            call.respondText("ERR:${c::class.simpleName}${refusal.orEmpty()}")
                        }
                    }
                    routing { post("/t") { call.respondText(action(call)) } }
                }
                answer = client.post("/t") { header("X-Member-Id", who.toString()) }.bodyAsText()
            }
            return answer
        }

        fun governance(call: ApplicationCall) = GovernanceService(call = call)

        fun elections(call: ApplicationCall) =
            ElectionService(call = call, streamGuard = NoOpSecretBallotStreamGuard, votingRightPolicy = VotingRightPolicy.LEGACY)

        fun consensus(call: ApplicationCall) =
            SystemicConsensusService(call = call, streamGuard = NoOpSecretBallotStreamGuard, votingRightPolicy = VotingRightPolicy.LEGACY)

        /** A manual committee with voting members, its meeting, and one scheduled motion. */
        class Scene(
            val committee: Uuid,
            val meeting: Uuid,
            val motion: Uuid,
            val people: List<Uuid>,
        )

        fun scene(): Scene {
            val committee = fx.committee()
            val people = (1..3).map { fx.member().also { m -> rc.mintLtr(member = m) } }
            people.forEach { fx.seat(committee = committee, member = it) }
            val meeting = rc.meeting(committee = committee)
            return Scene(committee, meeting, rc.motion(committee = committee, meeting = meeting, submitter = board), people)
        }

        fun openedRows(member: Uuid) =
            transaction {
                NoticeDeliveryTable
                    .selectAll()
                    .where { (NoticeDeliveryTable.memberId eq member) and (NoticeDeliveryTable.kind eq "DECISION_OPENED") }
                    .count()
            }

        fun mark(
            subject: String,
            status: String,
        ) = transaction {
            NoticeDeliveryTable.update({ NoticeDeliveryTable.refId eq Uuid.parse(subject) }) { it[NoticeDeliveryTable.status] = status }
        }

        /** Opens one subject of [kind] on the motion through the service and returns its id. */
        suspend fun open(
            kind: DecisionKind,
            s: Scene,
        ): String {
            val id =
                run(board) { call ->
                    when (kind) {
                        DecisionKind.VOTE -> governance(call).openVote(VoteOpenInput(motionId = s.motion.toString())).id
                        DecisionKind.ELECTION -> {
                            val election =
                                elections(call).openElection(
                                    ElectionOpenInput(motionId = s.motion.toString(), electionType = ElectionType.YES_NO, secret = false),
                                )
                            elections(call).appointElectionBoard(electionId = election.id, memberIds = s.people.map { it.toString() })
                            elections(call).openVoting(election.id).id
                        }
                        DecisionKind.CONSENSUS -> {
                            val k =
                                consensus(call).openSystemicConsensus(
                                    SystemicConsensusOpenInput(motionId = s.motion.toString(), secret = false),
                                )
                            consensus(call).addOption(systemicConsensusId = k.id, input = SystemicConsensusOptionInput(label = "Option A"))
                            consensus(call).freezeOptions(k.id).id
                        }
                    }
                }
            check(!id.startsWith("ERR")) { id }
            return id
        }

        suspend fun abort(
            kind: DecisionKind,
            id: String,
        ) {
            val answer =
                run(board) { call ->
                    when (kind) {
                        DecisionKind.VOTE -> governance(call).abortVote(id).id
                        DecisionKind.ELECTION -> elections(call).abortElection(id).id
                        DecisionKind.CONSENSUS -> consensus(call).abortSystemicConsensus(id).id
                    }
                }
            answer shouldBe id
        }

        suspend fun status(
            kind: DecisionKind,
            id: String,
            who: Uuid = board,
            wantedKind: String = kind.name,
        ): String =
            run(who) { call ->
                when (kind) {
                    DecisionKind.VOTE -> governance(call).openingNoticeStatus(subjectKind = wantedKind, subjectId = id)
                    DecisionKind.ELECTION -> elections(call).openingNoticeStatus(subjectKind = wantedKind, subjectId = id)
                    DecisionKind.CONSENSUS -> consensus(call).openingNoticeStatus(subjectKind = wantedKind, subjectId = id)
                }.suppressedRecipients.toString()
            }

        DecisionKind.entries.forEach { kind ->
            test("$kind: three delivered openings of a motion, the fourth is throttled and the status says so") {
                val s = scene()
                repeat(3) {
                    val id = open(kind, s)
                    mark(id, "ACCEPTED")
                    status(kind, id) shouldBe "0"
                    abort(kind, id)
                }
                val fourth = open(kind, s)
                s.people.forEach { openedRows(it) shouldBe 3L }
                status(kind, fourth) shouldBe s.people.size.toString()
            }
        }

        test("the throttle counts other kinds of subjects of the same motion together") {
            val s = scene()
            DecisionKind.entries.forEach { kind ->
                val id = open(kind, s)
                mark(id, "ACCEPTED")
                abort(kind, id)
            }
            val fourth = open(DecisionKind.VOTE, s)
            status(DecisionKind.VOTE, fourth) shouldBe "3"
        }

        test("notices that reached nobody do not count: pending of an aborted subject, skipped, cancelled, restored, failed") {
            val s = scene()
            listOf("PENDING", "SKIPPED", "CANCELLED", "RESTORED", "FAILED").forEach { state ->
                val id = open(DecisionKind.VOTE, s)
                mark(id, state)
                abort(DecisionKind.VOTE, id)
            }
            val next = open(DecisionKind.VOTE, s)
            status(DecisionKind.VOTE, next) shouldBe "0"
            s.people.forEach { openedRows(it) shouldBe 6L }
        }

        test("another motion, another recipient and notices older than 24 hours are not affected") {
            val s = scene()
            repeat(3) {
                val id = open(DecisionKind.VOTE, s)
                mark(id, "ACCEPTED")
                abort(DecisionKind.VOTE, id)
            }
            val other =
                Scene(s.committee, s.meeting, rc.motion(committee = s.committee, meeting = s.meeting, submitter = board), s.people)
            status(DecisionKind.VOTE, open(DecisionKind.VOTE, other)) shouldBe "0"
            val newcomer = fx.member().also { rc.mintLtr(member = it) }
            fx.seat(committee = s.committee, member = newcomer)
            val fourth = open(DecisionKind.VOTE, s)
            openedRows(newcomer) shouldBe 1L
            status(DecisionKind.VOTE, fourth) shouldBe "3"
            abort(DecisionKind.VOTE, fourth)
            transaction {
                NoticeDeliveryTable.update({ NoticeDeliveryTable.memberId inList s.people }) {
                    it[createdAt] =
                        DbClock.nowLocalDateTime().minusNotice(25.hours)
                }
            }
            status(DecisionKind.VOTE, open(DecisionKind.VOTE, s)) shouldBe "0"
        }

        test("further rounds of one consensus are not throttled by their own earlier rows") {
            val s = scene()
            val id = open(DecisionKind.CONSENSUS, s)
            (2..3).forEach { round ->
                mark(id, "ACCEPTED")
                val suppressed =
                    transaction {
                        DecisionNoticePlanner.onOpenedInTx(
                            kind = DecisionKind.CONSENSUS,
                            refId = Uuid.parse(id),
                            round = round,
                            meetingId = s.meeting,
                            policy = VotingRightPolicy.LEGACY,
                        )
                    }
                suppressed shouldBe 0
            }
            s.people.forEach { openedRows(it) shouldBe 3L }
        }

        test("the status needs the right to open and the right kind") {
            val s = scene()
            val id = open(DecisionKind.VOTE, s)
            status(DecisionKind.VOTE, id, who = s.people[0]) shouldBe "ERR:ForbiddenException"
            status(DecisionKind.VOTE, id, wantedKind = "ELECTION") shouldBe "ERR:BadRequestException"
            status(DecisionKind.ELECTION, id, wantedKind = "VOTE") shouldBe "ERR:BadRequestException"
            status(DecisionKind.CONSENSUS, id, wantedKind = "VOTE") shouldBe "ERR:BadRequestException"
        }

        test("two parallel openings of one motion: one wins, nobody gets more than three notices") {
            val s = scene()
            repeat(2) {
                val id = open(DecisionKind.VOTE, s)
                mark(id, "ACCEPTED")
                abort(DecisionKind.VOTE, id)
            }
            val answers =
                testApplicationParallel { call -> governance(call).openVote(VoteOpenInput(motionId = s.motion.toString())).id }(board)
            answers.count { !it.startsWith("ERR") } shouldBe 1
            s.people.forEach { openedRows(it) shouldBe 3L }
        }

        test("form refusals carry exactly code, field and row, and no id in the message") {
            val s = scene()
            open(DecisionKind.VOTE, s)
            run(board) { governance(it).openVote(VoteOpenInput(motionId = s.motion.toString())).id } shouldBe
                "ERR:FormRefusalException|VOTE_ALREADY_EXISTS|null|null|The motion already has an open or resolved vote."

            suspend fun create(
                previous: Uuid?,
                next: kotlinx.datetime.LocalDateTime? = null,
            ) = run(board) {
                governance(it)
                    .createMeeting(
                        MeetingInput(
                            committeeId = s.committee.toString(),
                            title = "Neu",
                            scheduledAt = kotlinx.datetime.LocalDateTime(2031, 1, 1, 18, 0),
                            location = null,
                            format = MeetingFormat.ONLINE,
                            previousMeetingId = previous?.toString(),
                            nextMeetingProposedAt = next,
                        ),
                    ).id
            }
            // the meeting of the scene is in the year 2999, so it is not before the new one
            create(previous = s.meeting) shouldBe
                "ERR:FormRefusalException|PREVIOUS_MEETING_NOT_ELIGIBLE|PREVIOUS_MEETING|null|The previous meeting is not before " +
                "this meeting."
            create(previous = null, next = kotlinx.datetime.LocalDateTime(2030, 1, 1, 18, 0)) shouldBe
                "ERR:FormRefusalException|NEXT_MEETING_NOT_AFTER|NEXT_MEETING|null|The next meeting is not after this meeting."
        }

        test("the attendance batch writes all rows, or none") {
            val s = scene()
            val outsider = fx.member()

            suspend fun batch(
                entries: List<AttendanceInput>,
                who: Uuid = board,
            ) = run(who) { call ->
                governance(
                    call,
                ).recordAttendanceBatch(meetingId = s.meeting.toString(), entries = entries).joinToString(",") { it.memberId }
            }

            fun rows() = transaction { AttendanceTable.selectAll().where { AttendanceTable.meetingId eq s.meeting }.count() }
            val good = s.people.map { AttendanceInput(memberId = it.toString(), status = AttendanceStatus.PRESENT) }

            fun refusal(
                code: String,
                row: Int,
            ) = "ERR:FormRefusalException|$code|null|$row|A member is not eligible for this meeting."

            batch(good + AttendanceInput(memberId = outsider.toString(), status = AttendanceStatus.PRESENT)) shouldBe
                refusal(code = "ATTENDANCE_NOT_ELIGIBLE", row = good.size)
            // a guest must be an ACTIVE member; in a mixed batch the FIRST refused row is named
            val inactive = fx.member(status = MemberStatus.FRIEND)
            val guestRow = AttendanceInput(memberId = inactive.toString(), status = AttendanceStatus.GUEST)
            val stranger = AttendanceInput(memberId = outsider.toString(), status = AttendanceStatus.PRESENT)
            batch(listOf(good[0], good[1], guestRow, stranger)) shouldBe
                refusal(code = "ATTENDANCE_GUEST_NOT_ACTIVE", row = 2)
            batch(emptyList()) shouldBe "ERR:BadRequestException"
            batch(good + good.first()) shouldBe "ERR:BadRequestException"
            batch((1..201).map { AttendanceInput(memberId = Uuid.random().toString(), status = AttendanceStatus.PRESENT) }) shouldBe
                "ERR:BadRequestException"
            batch(good, who = s.people[0]) shouldBe "ERR:ForbiddenException"
            rows() shouldBe 0L
            batch(good).split(",") shouldContainExactly s.people.map { it.toString() }
            rows() shouldBe 3L
            batch(listOf(AttendanceInput(memberId = s.people[0].toString(), status = AttendanceStatus.EXCUSED)))
            rows() shouldBe 3L
            transaction {
                MeetingTable.selectAll().where { MeetingTable.id eq s.meeting }.count() shouldBe 1L
            }
        }
    })

/** [count] requests at the same moment against one test application; each answer is the result or `ERR:<type>`. */
private fun testApplicationParallel(
    count: Int = 2,
    block: suspend (ApplicationCall) -> String,
): suspend (Uuid) -> List<String> =
    { who ->
        var answers = emptyList<String>()
        testApplication {
            application {
                install(StatusPages) {
                    exception<Throwable> { call, c -> call.respondText("ERR:${c::class.simpleName}") }
                }
                routing { post("/p") { call.respondText(block(call)) } }
            }
            startApplication()
            answers =
                coroutineScope {
                    (1..count).map { async { client.post("/p") { header("X-Member-Id", who.toString()) }.bodyAsText() } }.awaitAll()
                }
        }
        answers
    }
