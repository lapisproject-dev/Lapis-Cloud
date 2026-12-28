package network.lapis.cloud.server.governance.proxy

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.WrittenResolutionBallotTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.governance.session.AttendanceWriter
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.governance.session.SessionScene
import network.lapis.cloud.server.governance.session.scene
import network.lapis.cloud.server.governance.written.WrittenResolutionOperations
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.GovernanceReads
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AttendanceStatus
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.ProxyAdmissionDecision
import network.lapis.cloud.shared.domain.ProxyAdmissionInput
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.ResolutionDto
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.WrittenResolutionInput
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private const val ROUNDS = 3

/** V1.9.402 -- races of declarations, carried ballots and the last answer of a written resolution. Every block counts its rounds. */
abstract class DecisionPathsConcurrencyScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = SessionFixture()
        val policy = VotingRightPolicy.LEGACY
        val proxies = VotingProxyOperations(policy)
        val written = WrittenResolutionOperations(policy)
        beforeSpec { db.activate() }
        installLaneGuards(db = db, checkDeadlocks = true)
        afterSpec {
            fx.cleanup()
            db.deactivate()
        }

        fun sceneWith(): SessionScene {
            val s = fx.scene(peers = 5)
            enableDecisionPaths(admin = adminOf(fx), committee = s.committee, admission = ProxyAdmissionMode.ALL_MEETINGS)
            return s
        }

        suspend fun <T> race(vararg blocks: suspend () -> T): List<Result<T>> =
            coroutineScope { blocks.map { block -> async(Dispatchers.IO) { runCatching { block() } } }.awaitAll() }

        fun openProxies(s: SessionScene) =
            proxies.overview(current = s.lead, meetingId = s.meetingId).proxies.filter {
                it.status !=
                    VotingProxyStatus.REVOKED
            }

        test("A to B and B to A at once: exactly one declaration") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val (a, b) = s.peers
                val results =
                    race(
                        { proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId) },
                        { proxies.declare(current = b, meetingId = s.meetingId, holderId = a.memberId) },
                    )
                results.count { it.isSuccess } shouldBe 1
                openProxies(s) shouldHaveSize 1
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("two grantors for one holder with maximum one, and one grantor twice: one wins each") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val (a, b, c, d) = s.peers
                race(
                    { proxies.declare(current = a, meetingId = s.meetingId, holderId = c.memberId) },
                    { proxies.declare(current = b, meetingId = s.meetingId, holderId = c.memberId) },
                ).count { it.isSuccess } shouldBe 1
                race(
                    { proxies.declare(current = d, meetingId = s.meetingId, holderId = a.memberId) },
                    { proxies.declare(current = d, meetingId = s.meetingId, holderId = b.memberId) },
                ).count { it.isSuccess } shouldBe 1
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("'represented' and a declaration of the same person at once: exactly one wins") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val (a, b) = s.peers
                race(
                    {
                        transaction {
                            AttendanceWriter.upsert(
                                meetingId = s.meetingId,
                                memberId = a.memberId,
                                status = AttendanceStatus.REPRESENTED,
                                representedBy = b.memberId,
                                note = null,
                                now = LocalDateTime(2026, 1, 1, 0, 0),
                            )
                            Unit
                        }
                    },
                    {
                        proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
                        Unit
                    },
                ).count { it.isSuccess } shouldBe 1
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("grantor and holder cast at once: exactly one ballot for the grantor; own and carried ballot both succeed") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val grantor = s.peers[3]
                val holder = s.peers[4]
                proxies.declare(current = grantor, meetingId = s.meetingId, holderId = holder.memberId)
                fx.putAttendance(meetingId = s.meetingId, member = holder, status = AttendanceStatus.PRESENT)
                val election = openYesNoElection(s = s)
                val results =
                    coroutineScope {
                        listOf(
                            async(Dispatchers.IO) { castYes(voter = grantor, election = election) },
                            async(Dispatchers.IO) { castYes(voter = holder, election = election, onBehalfOf = grantor) },
                            async(Dispatchers.IO) { castYes(voter = holder, election = election) },
                        ).awaitAll()
                    }
                results[0].isSuccess shouldBe false
                results[1].isSuccess shouldBe true
                results[2].isSuccess shouldBe true
                ballotsOf(election) shouldBe setOf(grantor.memberId to holder.memberId, holder.memberId to null)
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("revocation against the carried ballot: the ballot is either written for an open proxy or refused") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val grantor = s.peers[3]
                val holder = s.peers[4]
                proxies.declare(current = grantor, meetingId = s.meetingId, holderId = holder.memberId)
                fx.putAttendance(meetingId = s.meetingId, member = holder, status = AttendanceStatus.PRESENT)
                val election = openYesNoElection(s = s)
                val proxyId = Uuid.parse(openProxies(s).single().id)
                val (cast, revoke) =
                    coroutineScope {
                        val c = async(Dispatchers.IO) { castYes(voter = holder, election = election, onBehalfOf = grantor) }
                        val r = async(Dispatchers.IO) { runCatching { proxies.revoke(current = grantor, proxyId = proxyId) } }
                        c.await() to r.await()
                    }
                revoke.isSuccess shouldBe true
                ballotsOf(election).size shouldBe if (cast.isSuccess) 1 else 0
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        fun start(s: SessionScene) =
            Uuid.parse(
                written
                    .start(
                        current = s.lead,
                        committeeId = s.committee,
                        input =
                            WrittenResolutionInput(
                                committeeId = s.committee.toString(),
                                title = "Umlauf",
                                text = "Text",
                                rule = WrittenResolutionRule.UNANIMOUS_CONSENT,
                                closesAt = OrganizationTimeZone.wallNow().plusWall(7.days),
                            ),
                    ).id,
            )

        fun book(s: SessionScene) = transaction { GovernanceReads.listResolutions(committeeId = s.committee) }

        test("the last two consents at once: one decision, one resolution; the same member twice: one answer") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val id = start(s)
                val (first, second) = s.everyone.takeLast(2)
                s.everyone.dropLast(2).forEach { written.cast(current = it, id = id, answer = ElectionAnswer.YES) }
                race(
                    { written.cast(current = first, id = id, answer = ElectionAnswer.YES) },
                    { written.cast(current = first, id = id, answer = ElectionAnswer.YES) },
                ).count { it.isSuccess } shouldBe 1
                race(
                    { written.cast(current = second, id = id, answer = ElectionAnswer.YES) },
                    { written.settle(id).let { written.get(current = s.lead, id = id) } },
                ).all { it.isSuccess } shouldBe true
                written.get(current = s.lead, id = id).status shouldBe WrittenResolutionStatus.ADOPTED
                book(s) shouldHaveSize 1
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("a meeting resolution and the last consent of a written resolution at once get different numbers") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val id = start(s)
                s.everyone.dropLast(1).forEach { written.cast(current = it, id = id, answer = ElectionAnswer.YES) }
                race(
                    {
                        written.cast(current = s.everyone.last(), id = id, answer = ElectionAnswer.YES)
                        Unit
                    },
                    {
                        recordQuorumResolution(s = s)
                        Unit
                    },
                ).all { it.isSuccess } shouldBe true
                book(s).map { it.number }.toSet() shouldHaveSize 2
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("two written resolutions of one committee deciding at once get different numbers") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val ids = listOf(start(s), start(s))
                ids.forEach { id -> s.everyone.dropLast(1).forEach { written.cast(current = it, id = id, answer = ElectionAnswer.YES) } }
                race(
                    { written.cast(current = s.everyone.last(), id = ids[0], answer = ElectionAnswer.YES) },
                    { written.cast(current = s.everyone.last(), id = ids[1], answer = ElectionAnswer.YES) },
                ).all { it.isSuccess } shouldBe true
                book(s).map { it.number }.toSet() shouldHaveSize 2
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        // V1.9.405 -- N1..N6: the decisions that can cross each other around a Sitzung and a deadline.

        fun failureKinds(results: List<Result<*>>) = results.mapNotNull { it.exceptionOrNull() }.map { it::class }

        fun admit(
            s: SessionScene,
            resolution: ResolutionDto,
            max: Int? = null,
        ) = proxies.decideAdmission(
            current = s.lead,
            meetingId = s.meetingId,
            input =
                ProxyAdmissionInput(
                    meetingId = s.meetingId.toString(),
                    decision = ProxyAdmissionDecision.ADMITTED,
                    max = max,
                    resolutionId = resolution.id,
                ),
        )

        fun perMeetingScene(max: Int = 1): SessionScene {
            val s = fx.scene(peers = 5)
            enableDecisionPaths(admin = adminOf(fx), committee = s.committee, max = max)
            return s
        }

        fun statuses(s: SessionScene) = proxies.overview(current = s.lead, meetingId = s.meetingId).proxies.map { it.status }

        test("N1 a revocation against the admission decision: a successful revocation never ends in ACTIVE") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = perMeetingScene()
                val (a, b) = s.peers
                proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
                val proxyId = Uuid.parse(openProxies(s).single().id)
                val resolution = recordQuorumResolution(s = s)
                val results =
                    race(
                        { proxies.revoke(current = a, proxyId = proxyId) },
                        { admit(s = s, resolution = resolution) },
                    )
                results[0].isSuccess shouldBe true
                results[1].isSuccess shouldBe true
                statuses(s) shouldBe listOf(VotingProxyStatus.REVOKED)
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("N2 one grantor, two holders at once: one declaration, the other is refused as a conflict") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val (a, b, c) = s.peers
                val results =
                    race(
                        { proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId) },
                        { proxies.declare(current = a, meetingId = s.meetingId, holderId = c.memberId) },
                    )
                results.count { it.isSuccess } shouldBe 1
                failureKinds(results) shouldBe listOf(ConflictException::class)
                openProxies(s) shouldHaveSize 1
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        fun expire(id: Uuid) =
            transaction {
                WrittenResolutionTable.update({ WrittenResolutionTable.id eq id }) {
                    it[closesAt] = OrganizationTimeZone.wallNow().plusWall((-1).minutes)
                }
            }

        fun answersOf(id: Uuid) =
            transaction {
                WrittenResolutionBallotTable.selectAll().where { WrittenResolutionBallotTable.writtenResolutionId eq id }.count()
            }

        fun countedOf(id: Uuid) =
            transaction {
                val row = WrittenResolutionTable.selectAll().where { WrittenResolutionTable.id eq id }.single()
                (row[WrittenResolutionTable.votesYes] ?: -1) + (row[WrittenResolutionTable.votesNo] ?: 0) +
                    (row[WrittenResolutionTable.votesAbstain] ?: 0)
            }

        test("N3 an answer against the settlement after the deadline: every stored answer is counted") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val id = start(s)
                written.cast(current = s.peers[0], id = id, answer = ElectionAnswer.YES)
                expire(id)
                val results =
                    race(
                        { written.cast(current = s.peers[1], id = id, answer = ElectionAnswer.YES) },
                        { written.settle(id) },
                    )
                results[1].isSuccess shouldBe true
                // the deadline has passed: the answer is refused (deadline or already decided), and nothing uncounted stays behind
                results[0].isSuccess shouldBe false
                answersOf(id) shouldBe countedOf(id).toLong()
                written.get(current = s.lead, id = id).status shouldBe WrittenResolutionStatus.NOT_REACHED
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("N4 two settlements of one overdue written resolution: one decision, one audit entry, no resolution") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = sceneWith()
                val id = start(s)
                expire(id)
                val before = auditCount(type = AuditEntityType.WRITTEN_RESOLUTION, entityId = id)
                race({ written.settle(id) }, { written.settle(id) }).all { it.isSuccess } shouldBe true
                written.get(current = s.lead, id = id).status shouldBe WrittenResolutionStatus.NOT_REACHED
                auditCount(type = AuditEntityType.WRITTEN_RESOLUTION, entityId = id) shouldBe before + 1
                book(s) shouldHaveSize 0
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("N5 closing the Sitzung against the admission decision ends in a consistent state") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = perMeetingScene()
                val (a, b) = s.peers
                val admin = adminOf(fx)
                proxies.declare(current = a, meetingId = s.meetingId, holderId = b.memberId)
                // the Sitzung was held in the room, so it may be marked HELD
                transaction {
                    MeetingTable.update({ MeetingTable.id eq s.meetingId }) { it[openedAt] = DbClock.nowLocalDateTime() }
                }
                val resolution = recordQuorumResolution(s = s)
                val (decision, close) =
                    coroutineScope {
                        val d = async(Dispatchers.IO) { runCatching { admit(s = s, resolution = resolution) } }
                        val c =
                            async(Dispatchers.IO) {
                                asRequest(member = admin) { call ->
                                    GovernanceService(
                                        call = call,
                                    ).updateMeetingStatus(meetingId = s.meetingId.toString(), status = MeetingStatus.HELD)
                                }
                            }
                        d.await() to c.await()
                    }
                close.getOrThrow()
                val meeting = transaction { MeetingTable.selectAll().where { MeetingTable.id eq s.meetingId }.single() }
                meeting[MeetingTable.status] shouldBe MeetingStatus.HELD
                (meeting[MeetingTable.proxyAdmissionDecision] != null) shouldBe decision.isSuccess
                statuses(s) shouldBe
                    listOf(if (decision.isSuccess) VotingProxyStatus.ENDED else VotingProxyStatus.NOT_ADMITTED)
                rounds++
            }
            rounds shouldBe ROUNDS
        }

        test("N6 lowering the maximum in the admission against a new declaration: the maximum is never exceeded") {
            var rounds = 0
            repeat(ROUNDS) {
                val s = perMeetingScene(max = 2)
                val (a, b, holder) = s.peers
                proxies.declare(current = a, meetingId = s.meetingId, holderId = holder.memberId)
                val resolution = recordQuorumResolution(s = s)
                val results =
                    race(
                        {
                            admit(s = s, resolution = resolution, max = 1)
                            Unit
                        },
                        {
                            proxies.declare(current = b, meetingId = s.meetingId, holderId = holder.memberId)
                            Unit
                        },
                    )
                results[0].isSuccess shouldBe true
                statuses(s).count { it == VotingProxyStatus.ACTIVE } shouldBe 1
                statuses(s).count { it == VotingProxyStatus.WAITING } shouldBe 0
                rounds++
            }
            rounds shouldBe ROUNDS
        }
    })
