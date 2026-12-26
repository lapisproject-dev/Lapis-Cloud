package network.lapis.cloud.server.notice

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import network.lapis.cloud.server.backup.RestoreIncompleteException
import network.lapis.cloud.server.backup.withDunningSwitchesOff
import network.lapis.cloud.server.conference.NoOpSecretBallotStreamGuard
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MeetingRsvpTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.db.generated.SystemicConsensusBallotTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.CommitteeSeatFixture
import network.lapis.cloud.server.rpc.ElectionService
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.rpc.NotificationSettingsService
import network.lapis.cloud.server.rpc.OrganizationSettingsService
import network.lapis.cloud.server.rpc.RuleCommitteeFixture
import network.lapis.cloud.server.rpc.SystemicConsensusService
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.MeetingRsvpDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.NotificationChannel
import network.lapis.cloud.shared.domain.NotificationSettingInput
import network.lapis.cloud.shared.domain.SystemicConsensusStatus
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/** V1.9.396 -- the RPC gates of the meeting answers, the own settings, the deadlines of elections and rounds, and the switches. */
abstract class NoticeRpcScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = CommitteeSeatFixture()
        val rc = RuleCommitteeFixture(fx)
        val json = Json { ignoreUnknownKeys = false }
        lateinit var board: Uuid
        beforeSpec {
            db.activate()
            board = fx.member(role = AccountRole.BOARD, displayName = "Rpc Vorstand")
        }
        beforeTest { db.assertActive() }
        afterSpec {
            transaction {
                NotificationSettingsCleanup.delete(fx.memberIds)
                MeetingRsvpTable.deleteWhere { MeetingRsvpTable.memberId inList fx.memberIds }
                SessionTable.deleteWhere { SessionTable.memberId inList fx.memberIds }
                SystemicConsensusBallotTable.deleteWhere { SystemicConsensusBallotTable.memberId inList fx.memberIds }
            }
            rc.cleanUp()
            fx.cleanUp()
            db.deactivate()
        }

        fun ApplicationTestBuilder.routes() {
            application {
                install(StatusPages) {
                    exception<NotFoundException> { call, c -> call.respondText(c.message.orEmpty(), status = HttpStatusCode.NotFound) }
                    exception<ConflictException> { call, c -> call.respondText(c.message, status = HttpStatusCode.Conflict) }
                    exception<ForbiddenException> { call, c -> call.respondText(c.message.orEmpty(), status = HttpStatusCode.Forbidden) }
                    exception<BadRequestException> { call, c -> call.respondText(c.message.orEmpty(), status = HttpStatusCode.BadRequest) }
                    exception<UnauthenticatedException> { call, c ->
                        call.respondText(c.message.orEmpty(), status = HttpStatusCode.Unauthorized)
                    }
                }
                routing {
                    fun governance(call: io.ktor.server.application.ApplicationCall) = GovernanceService(call = call)
                    post("/t/rsvp/{meetingId}") {
                        val answer = call.request.queryParameters["answer"]?.let { MeetingRsvpAnswer.valueOf(it) }
                        val dto = governance(call).setMeetingRsvp(meetingId = call.parameters["meetingId"]!!, answer = answer)
                        call.respondText(json.encodeToString(MeetingRsvpDto.serializer(), dto))
                    }
                    post("/t/rsvp-read/{meetingId}") {
                        val dto = governance(call).getMeetingRsvp(call.parameters["meetingId"]!!)
                        call.respondText(json.encodeToString(MeetingRsvpDto.serializer(), dto))
                    }
                    post("/t/setting/{category}/{channel}") {
                        NotificationSettingsService(
                            call = call,
                            writeLimiter = FederationInboxRateLimiter(maxRequests = 100, window = 1.hours),
                        ).setNotificationSetting(
                            NotificationSettingInput(
                                category = NotificationCategory.valueOf(call.parameters["category"]!!),
                                channel = NotificationChannel.valueOf(call.parameters["channel"]!!),
                                enabled = false,
                            ),
                        )
                        call.respondText("ok")
                    }
                    post("/t/election-deadline/{id}") {
                        ElectionService(
                            votingRightPolicy = VotingRightPolicy.LEGACY,
                            call = call,
                            streamGuard = NoOpSecretBallotStreamGuard,
                        ).setElectionDeadline(
                            electionId = call.parameters["id"]!!,
                            closesAt = call.request.queryParameters["closesAt"]?.let { LocalDateTime.parse(it) },
                        )
                        call.respondText("ok")
                    }
                    post("/t/rating-deadline/{id}") {
                        SystemicConsensusService(
                            call = call,
                            streamGuard = NoOpSecretBallotStreamGuard,
                            votingRightPolicy = VotingRightPolicy.LEGACY,
                        ).setRatingDeadline(
                            systemicConsensusId = call.parameters["id"]!!,
                            closesAt = call.request.queryParameters["closesAt"]?.let { LocalDateTime.parse(it) },
                        )
                        call.respondText("ok")
                    }
                    post("/t/switch/{which}") {
                        val service =
                            OrganizationSettingsService(
                                call = call,
                                pulpitRecording = network.lapis.cloud.server.encounter.NO_PULPIT_RECORDING,
                            )
                        if (call.parameters["which"] == "decisions") {
                            service.updateDecisionNoticesEnabled(true)
                        } else {
                            service.updateAppointmentRemindersEnabled(true)
                        }
                        call.respondText("ok")
                    }
                }
            }
        }

        suspend fun io.ktor.client.HttpClient.act(
            who: Uuid,
            path: String,
        ): HttpResponse = post(path) { header("X-Member-Id", who.toString()) }

        fun wallIn(hours: Int) = OrganizationTimeZone.wallNow().plusWall(hours.hours)

        test("meeting answers: the audience answers, only the chair sees counters and quorum, a stranger sees nothing") {
            val committee = fx.committee()
            val chair = fx.member()
            val member = fx.member()
            val stranger = fx.member()
            fx.seat(committee = committee, member = chair, role = CommitteeRole.CHAIR)
            fx.seat(committee = committee, member = member)
            val meeting = rc.meeting(committee = committee)
            testApplication {
                routes()
                val own = client.act(member, "/t/rsvp/$meeting?answer=YES")
                own.status shouldBe HttpStatusCode.OK
                val dto = json.decodeFromString(MeetingRsvpDto.serializer(), own.bodyAsText())
                dto.own shouldBe MeetingRsvpAnswer.YES
                dto.summary shouldBe null
                val read = client.act(chair, "/t/rsvp-read/$meeting").bodyAsText()
                val summary = json.decodeFromString(MeetingRsvpDto.serializer(), read).summary!!
                summary.yes shouldBe 1
                summary.noAnswer shouldBe 1
                summary.expectedQuorumReached shouldBe true
                client.act(stranger, "/t/rsvp/$meeting?answer=YES").status shouldBe HttpStatusCode.NotFound
                client.act(stranger, "/t/rsvp-read/$meeting").status shouldBe HttpStatusCode.NotFound
                client.act(member, "/t/rsvp/${Uuid.random()}?answer=YES").status shouldBe HttpStatusCode.NotFound
                val past = rc.meeting(committee = committee, scheduledAt = wallIn(-1))
                client.act(member, "/t/rsvp/$past?answer=NO").status shouldBe HttpStatusCode.Conflict
            }
        }

        test("own settings: real session only, no mail for messages, no decision category for a friend") {
            val member = fx.member()
            val friend = fx.member(status = MemberStatus.FRIEND)
            val token = SessionStore.createSession(member).rawToken
            val friendToken = SessionStore.createSession(friend).rawToken
            testApplication {
                routes()

                suspend fun set(
                    bearer: String,
                    path: String,
                ) = client.post("/t/setting/$path") { header("Authorization", "Bearer $bearer") }.status
                client.act(member, "/t/setting/DECISIONS/MAIL").status shouldBe HttpStatusCode.Unauthorized
                set(token, "MESSAGES/MAIL") shouldBe HttpStatusCode.BadRequest
                set(friendToken, "DECISIONS/PUSH") shouldBe HttpStatusCode.Forbidden
                set(token, "DECISIONS/MAIL") shouldBe HttpStatusCode.OK
                transaction {
                    NotificationSettings.stored(member) shouldBe
                        mapOf((NotificationCategory.DECISIONS to NotificationChannel.MAIL) to false)
                    NotificationSettings.stored(friend) shouldBe emptyMap()
                }
            }
        }

        test("an election deadline is free in preparation and can only be prolonged while the election is open") {
            val committee = fx.committee()
            val meeting = rc.meeting(committee = committee)
            val member = fx.member()

            fun election(status: ElectionStatus) =
                rc.electionRow(
                    meeting = meeting,
                    motion = rc.motion(committee = committee, meeting = meeting, submitter = board),
                    opener = board,
                    target = null,
                    status = status,
                )

            fun stored(id: Uuid) =
                transaction { ElectionTable.selectAll().where { ElectionTable.id eq id }.single()[ElectionTable.closesAt] }
            val preparing = election(ElectionStatus.PREPARATION)
            val open = election(ElectionStatus.OPEN)
            val old = wallIn(5)
            transaction {
                ElectionTable.update({ ElectionTable.id eq open }) {
                    it[votingOpenedAt] = DbClock.nowLocalDateTime()
                    it[closesAt] = old
                }
            }
            testApplication {
                routes()
                client.act(member, "/t/election-deadline/$preparing?closesAt=${wallIn(5)}").status shouldBe HttpStatusCode.Forbidden
                client.act(board, "/t/election-deadline/$preparing?closesAt=${wallIn(5)}").status shouldBe HttpStatusCode.OK
                client.act(board, "/t/election-deadline/$preparing").status shouldBe HttpStatusCode.OK
                stored(preparing) shouldBe null
                client.act(board, "/t/election-deadline/$open").status shouldBe HttpStatusCode.Conflict
                client.act(board, "/t/election-deadline/$open?closesAt=${wallIn(3)}").status shouldBe HttpStatusCode.Conflict
                client.act(board, "/t/election-deadline/$open?closesAt=${wallIn(9)}").status shouldBe HttpStatusCode.OK
                val closed = election(ElectionStatus.CLOSED)
                client.act(board, "/t/election-deadline/$closed?closesAt=${wallIn(9)}").status shouldBe HttpStatusCode.Conflict
            }
        }

        test("a rating round without a rating can still be shortened, after the first rating it can only be prolonged") {
            val committee = fx.committee()
            val meeting = rc.meeting(committee = committee)
            val round =
                rc.consensusRow(
                    meeting = meeting,
                    motion = rc.motion(committee = committee, meeting = meeting, submitter = board),
                    opener = board,
                    status = SystemicConsensusStatus.RATING,
                )
            transaction {
                SystemicConsensusTable.update({ SystemicConsensusTable.id eq round }) {
                    it[ratingOpenedAt] = DbClock.nowLocalDateTime()
                    it[closesAt] = wallIn(10)
                }
            }
            testApplication {
                routes()
                client.act(board, "/t/rating-deadline/$round?closesAt=${wallIn(5)}").status shouldBe HttpStatusCode.OK
                client.act(board, "/t/rating-deadline/$round").status shouldBe HttpStatusCode.Conflict
                transaction {
                    SystemicConsensusBallotTable.insert {
                        it[id] = Uuid.random()
                        it[systemicConsensusId] = round
                        it[receiptCode] = "r"
                        it[castAt] = DbClock.nowLocalDateTime()
                        it[SystemicConsensusBallotTable.round] = 1
                        it[memberId] = board
                    }
                }
                client.act(board, "/t/rating-deadline/$round?closesAt=${wallIn(3)}").status shouldBe HttpStatusCode.Conflict
                client.act(board, "/t/rating-deadline/$round?closesAt=${wallIn(12)}").status shouldBe HttpStatusCode.OK
            }
        }

        test("neither notice switch can be turned on without a configured mail") {
            val admin = fx.member(role = AccountRole.ADMIN)
            testApplication {
                routes()
                for (which in listOf("decisions", "appointments")) {
                    val response = client.act(admin, "/t/switch/$which")
                    response.status shouldBe HttpStatusCode.Conflict
                    response.bodyAsText() shouldContain "not configured"
                }
                transaction {
                    NotificationSwitch.decisionNoticesEnabled() shouldBe false
                    NotificationSwitch.appointmentRemindersEnabled() shouldBe false
                }
            }
        }

        test("a restore writes all four mail switches off and refuses a non-boolean value") {
            val columns =
                listOf("dunning_enabled", "receivable_dunning_enabled", "decision_notices_enabled", "appointment_reminders_enabled")
            val restored = withDunningSwitchesOff(buildJsonObject { columns.forEach { put(it, true) } })
            columns.forEach { restored.getValue(it).jsonPrimitive.booleanOrNull shouldBe false }
            columns.forEach { column ->
                shouldThrow<RestoreIncompleteException> { withDunningSwitchesOff(buildJsonObject { put(column, "yes") }) }
            }
        }
    })
