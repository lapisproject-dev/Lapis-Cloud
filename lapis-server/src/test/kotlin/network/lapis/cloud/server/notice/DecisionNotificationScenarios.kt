package network.lapis.cloud.server.notice

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import network.lapis.cloud.server.backup.neutralizeQueueRow
import network.lapis.cloud.server.conference.NoOpSecretBallotStreamGuard
import network.lapis.cloud.server.conference.SecretBallotStreamGuard
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.NoticeDeliveryTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.db.generated.VoteBallotTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.governance.deadline.DecisionDeadlinePoller
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.member.MemberVotingRights
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.CommitteeSeatFixture
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.rpc.RuleCommitteeFixture
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.ElectionType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.NotificationChannel
import network.lapis.cloud.shared.domain.SystemicConsensusAggregation
import network.lapis.cloud.shared.domain.SystemicConsensusBindingness
import network.lapis.cloud.shared.domain.SystemicConsensusStatus
import network.lapis.cloud.shared.domain.SystemicConsensusTiebreakRule
import network.lapis.cloud.shared.domain.VoteBallotInput
import network.lapis.cloud.shared.domain.VoteDto
import network.lapis.cloud.shared.domain.VoteOpenInput
import network.lapis.cloud.shared.domain.VoteStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DecisionDeadlinePassedException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private class SentNotice(
    val to: String,
    val subject: String,
    val body: String,
    val purpose: String,
)

/**
 * V1.9.396 -- deadlines (cast refusal, automatic close, extension) and the notice ledger (who gets a row, how the worker works it off,
 * what a restore does), on H2 and PostgreSQL alike. No real mail and no real push: the sender is a fake.
 */
abstract class DecisionNotificationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = CommitteeSeatFixture()
        val rc = RuleCommitteeFixture(fx)
        val json = Json { ignoreUnknownKeys = false }
        lateinit var board: Uuid
        beforeSpec {
            db.activate()
            board = fx.member(role = AccountRole.BOARD, displayName = "Frist Vorstand")
        }
        beforeTest { db.assertActive() }
        afterSpec {
            transaction {
                // The H2 database is shared with other specs: leave nothing behind.
                NoticeDeliveryTable.deleteAll()
                NotificationSettingsCleanup.delete(fx.memberIds)
                OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
                    it[decisionNoticesEnabled] = false
                }
                MotionTable.update({ MotionTable.id inList rc.motionIds }) { it[amendsMotionId] = null }
                ElectionTable.deleteWhere { ElectionTable.meetingId inList rc.meetingIds }
                SystemicConsensusTable.deleteWhere { SystemicConsensusTable.meetingId inList rc.meetingIds }
            }
            rc.cleanUp()
            fx.cleanUp()
            db.deactivate()
        }

        fun admin() = CurrentMember(memberId = board, role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)

        fun switches(on: Boolean) =
            transaction {
                NotificationSwitch.setDecisionNoticesInTx(enabled = on, actor = admin(), now = DbClock.nowLocalDateTime())
            }

        fun ApplicationTestBuilder.routes() {
            application {
                install(StatusPages) {
                    exception<DecisionDeadlinePassedException> { call, c -> call.respondText(c.message, status = HttpStatusCode.Gone) }
                    exception<ConflictException> { call, c -> call.respondText(c.message, status = HttpStatusCode.Conflict) }
                }
                routing {
                    post("/t/open/{motionId}") {
                        val closesAt = call.request.queryParameters["closesAt"]?.let { LocalDateTime.parse(it) }
                        val dto =
                            GovernanceService(call = call)
                                .openVote(VoteOpenInput(motionId = call.parameters["motionId"]!!, closesAt = closesAt))
                        call.respondText(json.encodeToString(VoteDto.serializer(), dto))
                    }
                    post("/t/cast/{voteId}/{optionId}") {
                        GovernanceService(call = call).castVoteBallot(
                            VoteBallotInput(
                                voteId = call.parameters["voteId"]!!,
                                optionId = call.parameters["optionId"]!!,
                                stakeLtr = BigDecimal("1.00"),
                            ),
                        )
                        call.respondText("ok")
                    }
                    post("/t/extend/{voteId}") {
                        val dto =
                            GovernanceService(call = call).extendVoteDeadline(
                                voteId = call.parameters["voteId"]!!,
                                closesAt = LocalDateTime.parse(call.request.queryParameters["closesAt"]!!),
                            )
                        call.respondText(json.encodeToString(VoteDto.serializer(), dto))
                    }
                }
            }
        }

        suspend fun io.ktor.client.HttpClient.act(
            who: Uuid,
            path: String,
        ): HttpResponse = post(path) { header("X-Member-Id", who.toString()) }

        fun wallNow() = OrganizationTimeZone.wallNow()

        /** A manual committee with [count] voting members (with LTR and a verified address) and a friend who is seated too. */
        fun group(count: Int): Triple<Uuid, List<Uuid>, Uuid> {
            val committee = fx.committee()
            val people = (1..count).map { fx.member().also { m -> rc.mintLtr(member = m) } }
            people.forEach { fx.seat(committee = committee, member = it) }
            val friend = fx.member(status = MemberStatus.FRIEND)
            fx.seat(committee = committee, member = friend)
            transaction {
                people.forEach { m -> MemberTable.update({ MemberTable.id eq m }) { it[emailVerifiedAt] = DbClock.nowLocalDateTime() } }
            }
            return Triple(committee, people, friend)
        }

        suspend fun io.ktor.client.HttpClient.open(
            committee: Uuid,
            closesAt: LocalDateTime?,
        ): HttpResponse {
            val motion = rc.motion(committee = committee, meeting = rc.meeting(committee = committee), submitter = board)
            val query = closesAt?.let { "?closesAt=$it" }.orEmpty()
            return act(board, "/t/open/$motion$query")
        }

        fun voteOf(body: String) = json.decodeFromString(VoteDto.serializer(), body)

        fun statusOf(vote: VoteDto) =
            transaction { VoteTable.selectAll().where { VoteTable.id eq Uuid.parse(vote.id) }.single()[VoteTable.status] }

        fun expire(
            vote: VoteDto,
            ago: kotlin.time.Duration = 1.seconds,
        ) = transaction {
            VoteTable.update({ VoteTable.id eq Uuid.parse(vote.id) }) { it[closesAt] = wallNow().plusWall(-ago) }
        }

        fun rows(vote: VoteDto) =
            transaction {
                NoticeDeliveryTable.selectAll().where { NoticeDeliveryTable.refId eq Uuid.parse(vote.id) }.toList()
            }

        fun poller() = DecisionDeadlinePoller(votingRightPolicy = VotingRightPolicy.LEGACY, streamGuard = NoOpSecretBallotStreamGuard)

        fun worker(
            sent: MutableList<SentNotice>,
            outcome: NoticeSendOutcome = NoticeSendOutcome.ACCEPTED,
        ) = NoticeDeliveryWorker(
            sender =
                NoticeMailSender { to, subject, body, purpose ->
                    sent += SentNotice(to = to, subject = subject, body = body, purpose = purpose)
                    outcome
                },
            votingRightPolicy = VotingRightPolicy.LEGACY,
            publicBaseUrl = { "https://example.org" },
            language = { "de" },
        )

        test("a deadline under one hour or over ninety days is refused at the opening") {
            switches(false)
            val (committee) = group(2)
            testApplication {
                routes()
                client.open(committee, wallNow().plusWall(59.minutes)).status shouldBe HttpStatusCode.Conflict
                client.open(committee, wallNow().plusWall(90.days + 1.hours)).status shouldBe HttpStatusCode.Conflict
                client.open(committee, wallNow().plusWall(2.hours)).status shouldBe HttpStatusCode.OK
            }
        }

        test("a ballot at or after the deadline is refused; the poller then closes the vote once, with an audit entry without actor") {
            switches(false)
            val (committee, people) = group(3)
            testApplication {
                routes()
                val vote = voteOf(client.open(committee, wallNow().plusWall(2.hours)).bodyAsText())
                client.act(people[0], "/t/cast/${vote.id}/${vote.options.first().id}").status shouldBe HttpStatusCode.OK
                poller().tick()
                statusOf(vote) shouldBe VoteStatus.OPEN
                expire(vote)
                client.act(people[1], "/t/cast/${vote.id}/${vote.options.first().id}").status shouldBe HttpStatusCode.Gone
                poller().tick()
                poller().tick()
                statusOf(vote) shouldBe VoteStatus.CLOSED
                val id = Uuid.parse(vote.id)
                transaction {
                    ResolutionTable.selectAll().where { ResolutionTable.voteId eq id }.count() shouldBe 1L
                    VoteBallotTable.selectAll().where { VoteBallotTable.voteId eq id }.single()[VoteBallotTable.settledLtr] shouldNotBe null
                    val audit =
                        AuditLogEntryTable
                            .selectAll()
                            .where {
                                (AuditLogEntryTable.entityType eq AuditEntityType.DECISION) and (AuditLogEntryTable.entityId eq id)
                            }.single()
                    audit[AuditLogEntryTable.action] shouldBe AuditAction.AUTO_CLOSED
                    audit[AuditLogEntryTable.actorMemberId] shouldBe null
                }
            }
        }

        test("a guard (pending amendment) keeps the vote open and the ballot stays refused") {
            switches(false)
            val (committee, people) = group(2)
            testApplication {
                routes()
                val vote = voteOf(client.open(committee, wallNow().plusWall(2.hours)).bodyAsText())
                transaction {
                    val main = VoteTable.selectAll().where { VoteTable.id eq Uuid.parse(vote.id) }.single()[VoteTable.motionId]
                    val amendment =
                        rc.motion(committee = committee, meeting = rc.meeting(committee = committee), submitter = board)
                    MotionTable.update({ MotionTable.id eq amendment }) { it[amendsMotionId] = main }
                }
                expire(vote)
                poller().tick()
                statusOf(vote) shouldBe VoteStatus.OPEN
                client.act(people[0], "/t/cast/${vote.id}/${vote.options.first().id}").status shouldBe HttpStatusCode.Gone
            }
        }

        test("a deadline can only be prolonged, never shortened or revived") {
            switches(false)
            val (committee) = group(2)
            testApplication {
                routes()
                val closesAt = wallNow().plusWall(5.hours)
                val vote = voteOf(client.open(committee, closesAt).bodyAsText())
                val shorter = wallNow().plusWall(3.hours)
                client.act(board, "/t/extend/${vote.id}?closesAt=$shorter").status shouldBe HttpStatusCode.Conflict
                client.act(board, "/t/extend/${vote.id}?closesAt=$closesAt").status shouldBe HttpStatusCode.Conflict
                val later = wallNow().plusWall(10.hours)
                client.act(board, "/t/extend/${vote.id}?closesAt=$later").status shouldBe HttpStatusCode.OK
                expire(vote)
                client.act(board, "/t/extend/${vote.id}?closesAt=$later").status shouldBe HttpStatusCode.Gone
            }
        }

        test("an opened vote writes one ledger row per voter, none for a friend and none while the switch is off") {
            val (committee, people, friend) = group(3)
            testApplication {
                routes()
                switches(false)
                rows(voteOf(client.open(committee, null).bodyAsText())).size shouldBe 0
                switches(true)
                val vote = voteOf(client.open(committee, null).bodyAsText())
                val written = rows(vote)
                written.map { it[NoticeDeliveryTable.memberId] } shouldContainExactlyInAnyOrder people
                written.any { it[NoticeDeliveryTable.memberId] == friend } shouldBe false
                written.map { it[NoticeDeliveryTable.status] }.toSet() shouldBe setOf("PENDING")
                switches(false)
            }
        }

        test("the worker hands each row to the outbox once; a switched-off mail and a lost voting right are skipped") {
            val (committee, people) = group(3)
            testApplication {
                routes()
                // Ends the open rows of the earlier tests.
                switches(false)
                worker(mutableListOf()).tick()
                switches(true)
                val vote = voteOf(client.open(committee, wallNow().plusWall(3.days)).bodyAsText())
                transaction {
                    NotificationSettings.setInTx(
                        memberId = people[1],
                        category = NotificationCategory.DECISIONS,
                        channel = NotificationChannel.MAIL,
                        enabled = false,
                        now = DbClock.nowLocalDateTime(),
                    )
                    MemberVotingRights.setManualLocked(
                        actor = admin(),
                        targetRow = MemberTable.selectAll().where { MemberTable.id eq people[2] }.single(),
                        value = false,
                        now = DbClock.nowLocalDateTime(),
                    )
                }
                val sent = mutableListOf<SentNotice>()
                worker(sent).tick()
                worker(sent).tick()
                sent.size shouldBe 1
                sent.single().purpose shouldBe "decision-opened"
                sent.single().subject shouldContain "Neue Abstimmung"
                sent.single().body shouldContain "https://example.org/app#/meetings/"
                sent.single().body shouldNotContain "YES"
                rows(vote).associate { it[NoticeDeliveryTable.memberId] to it[NoticeDeliveryTable.status] } shouldBe
                    mapOf(people[0] to "ACCEPTED", people[1] to "SKIPPED", people[2] to "SKIPPED")
                switches(false)
            }
        }

        test("switching the notices off cancels the open rows without sending") {
            val (committee) = group(2)
            testApplication {
                routes()
                switches(true)
                val vote = voteOf(client.open(committee, null).bodyAsText())
                switches(false)
                val sent = mutableListOf<SentNotice>()
                worker(sent).tick()
                sent.size shouldBe 0
                rows(vote).map { it[NoticeDeliveryTable.status] }.toSet() shouldBe setOf("CANCELLED")
            }
        }

        test("a reminder goes once, only to those who have not voted, and only for a running time of two days or more") {
            val (committee, people) = group(3)
            testApplication {
                routes()
                switches(true)
                val vote = voteOf(client.open(committee, wallNow().plusWall(20.hours)).bodyAsText())
                val long = voteOf(client.open(committee, wallNow().plusWall(20.hours)).bodyAsText())
                client.act(people[0], "/t/cast/${long.id}/${long.options.first().id}").status shouldBe HttpStatusCode.OK
                // `long` was opened three days ago, `vote` just now.
                transaction {
                    VoteTable.update({ VoteTable.id eq Uuid.parse(long.id) }) {
                        it[openedAt] = DbClock.nowLocalDateTime().minusNotice(3.days)
                    }
                }
                worker(mutableListOf()).tick()
                worker(mutableListOf()).tick()
                val reminders = { v: VoteDto ->
                    rows(v).filter { it[NoticeDeliveryTable.kind] == "DECISION_REMINDER" }.map { it[NoticeDeliveryTable.memberId] }
                }
                reminders(long) shouldContainExactlyInAnyOrder listOf(people[1], people[2])
                reminders(vote) shouldBe emptyList()
                switches(false)
            }
        }

        test("an overdue election and consensus round close once, and a secret one resumes the streams after the commit") {
            switches(false)
            val committee = fx.committee()
            val meeting = rc.meeting(committee = committee)
            val electionId = Uuid.random()
            val consensusId = Uuid.random()
            val past = wallNow().plusWall(-1.minutes)
            val stamp = DbClock.nowLocalDateTime()
            val electionMotion = rc.motion(committee = committee, meeting = meeting, submitter = board)
            val consensusMotion = rc.motion(committee = committee, meeting = meeting, submitter = board)
            transaction {
                ElectionTable.insert {
                    it[ElectionTable.id] = electionId
                    it[motionId] = electionMotion
                    it[activeMotionId] = electionMotion
                    it[meetingId] = meeting
                    it[title] = "Frist-Wahl"
                    it[electionType] = ElectionType.YES_NO
                    it[secret] = true
                    it[seatCount] = 1
                    it[requiredMajorityPercent] = 50
                    it[status] = ElectionStatus.OPEN
                    it[openedBy] = board
                    it[openedAt] = stamp
                    it[votingOpenedAt] = stamp
                    it[tallyThreshold] = 2
                    it[closesAt] = past
                }
                SystemicConsensusTable.insert {
                    it[SystemicConsensusTable.id] = consensusId
                    it[motionId] = consensusMotion
                    it[meetingId] = meeting
                    it[title] = "Frist-Konsens"
                    it[status] = SystemicConsensusStatus.RATING
                    it[secret] = false
                    it[scaleMax] = 10
                    it[aggregation] = SystemicConsensusAggregation.MEAN
                    it[tiebreakRule] = SystemicConsensusTiebreakRule.LOWEST_MAX_RESISTANCE
                    it[groupConflictViableThreshold] = BigDecimal("0.2")
                    it[groupConflictWarnThreshold] = BigDecimal("0.5")
                    it[statusQuoOptionAuto] = true
                    it[bindingness] = SystemicConsensusBindingness.ADVISORY
                    it[maxRounds] = 3
                    it[round] = 1
                    it[openedBy] = board
                    it[openedAt] = stamp
                    it[ratingOpenedAt] = stamp
                    it[closesAt] = past
                }
            }
            val resumed = mutableListOf<Uuid>()
            val guard =
                object : SecretBallotStreamGuard by NoOpSecretBallotStreamGuard {
                    override suspend fun resumeStreamsForMeeting(meetingId: Uuid) {
                        // No transaction may be open here (D7).
                        TransactionManager.currentOrNull() shouldBe null
                        resumed += meetingId
                    }
                }
            val closer = DecisionDeadlinePoller(votingRightPolicy = VotingRightPolicy.LEGACY, streamGuard = guard)
            closer.tick()
            closer.tick()
            resumed shouldBe listOf(meeting)
            transaction {
                ElectionTable.selectAll().where { ElectionTable.id eq electionId }.single()[ElectionTable.status] shouldBe
                    ElectionStatus.CLOSED
                SystemicConsensusTable
                    .selectAll()
                    .where { SystemicConsensusTable.id eq consensusId }
                    .single()[SystemicConsensusTable.status] shouldBe SystemicConsensusStatus.CLOSED
                AuditLogEntryTable
                    .selectAll()
                    .where { AuditLogEntryTable.action eq AuditAction.AUTO_CLOSED }
                    .map { it[AuditLogEntryTable.entityId] }
                    .filter { it == electionId || it == consensusId }
                    .size shouldBe 2
            }
        }

        test("free text can never break out of the subject line") {
            val rendered =
                NoticeMailTexts.decision(
                    language = "de",
                    reminder = false,
                    kind = network.lapis.cloud.server.governance.deadline.DecisionKind.VOTE,
                    organization = "Org",
                    committee = "Vorstand",
                    title = "Titel\r\nBcc: x@example.org\u2028weiter",
                    closesAt = null,
                    zone = "Europe/Berlin",
                    link = "https://example.org/app",
                )
            rendered.subject shouldBe "Neue Abstimmung: Titel Bcc: x@example.org weiter"
            rendered.body shouldContain "Frist: ohne Frist"
        }

        test("a restore never resumes a PENDING notice and writes the notice switches off") {
            val pending = buildJsonObject { put("status", "PENDING") }
            val restored = neutralizeQueueRow(table = "notice_delivery", row = pending, now = DbClock.nowLocalDateTime())
            restored.getValue("status").jsonPrimitive.content shouldBe "RESTORED"
            val done = buildJsonObject { put("status", JsonPrimitive("ACCEPTED")) }
            neutralizeQueueRow(table = "notice_delivery", row = done, now = DbClock.nowLocalDateTime()) shouldBe done
        }

        test("only an administrator switches the notices") {
            shouldThrow<network.lapis.cloud.shared.rpc.ForbiddenException> {
                transaction {
                    NotificationSwitch.setDecisionNoticesInTx(
                        enabled = true,
                        actor = CurrentMember(memberId = board, role = AccountRole.BOARD, status = MemberStatus.ACTIVE),
                        now = DbClock.nowLocalDateTime(),
                    )
                }
            }
        }
    })
