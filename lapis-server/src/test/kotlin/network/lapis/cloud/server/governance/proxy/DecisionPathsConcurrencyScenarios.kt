package network.lapis.cloud.server.governance.proxy

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.governance.session.AttendanceWriter
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.governance.session.SessionScene
import network.lapis.cloud.server.governance.session.scene
import network.lapis.cloud.server.governance.written.WrittenResolutionOperations
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.GovernanceReads
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AttendanceStatus
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.WrittenResolutionInput
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.days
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
    })
