package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.rpc.MemberStatisticsFixtures
import network.lapis.cloud.server.security.OnlineSessionCountsSupport.minus
import network.lapis.cloud.server.security.OnlineSessionCountsSupport.plus
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** V1.9.392 (PERF-05) -- `last_used_at` is throttled to one write per [LAST_USED_TOUCH_INTERVAL], on H2 and on PostgreSQL. */
abstract class SessionTouchScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fixtures = MemberStatisticsFixtures()

        beforeSpec { db.activate() }
        installLaneGuards(db = db, checkDeadlocks = true)
        afterEach {
            transaction { SessionTable.deleteWhere { SessionTable.memberId inList fixtures.memberIds } }
            fixtures.cleanUp()
        }
        afterSpec { db.deactivate() }

        fun now(): LocalDateTime = DbClock.nowLocalDateTime(TimeZone.UTC)

        fun session(): Pair<Uuid, String> {
            val member = fixtures.member(role = AccountRole.MEMBER)
            return member to SessionStore.createSession(member).rawToken
        }

        fun lastUsed(token: String): LocalDateTime? =
            transaction {
                SessionTable
                    .selectAll()
                    .where { SessionTable.tokenHash eq SessionTokens.hash(token) }
                    .single()[SessionTable.lastUsedAt]
            }

        fun set(
            token: String,
            lastUsedAt: LocalDateTime? = null,
            expiresAt: LocalDateTime? = null,
            revokedAt: LocalDateTime? = null,
        ) {
            transaction {
                SessionTable.update({ SessionTable.tokenHash eq SessionTokens.hash(token) }) {
                    it[SessionTable.lastUsedAt] = lastUsedAt
                    if (expiresAt != null) it[SessionTable.expiresAt] = expiresAt
                    if (revokedAt != null) it[SessionTable.revokedAt] = revokedAt
                }
            }
        }

        test("a session never used is touched by the first resolve") {
            val (member, token) = session()
            lastUsed(token) shouldBe null
            val before = now().minus(1.seconds)
            SessionStore.resolve(token)?.memberId shouldBe member
            val value = lastUsed(token)!!
            (value >= before && value <= now().plus(1.seconds)).shouldBeTrue()
        }

        test("a recently used session is not written again") {
            val (_, token) = session()
            val recent = now().minus(30.seconds)
            set(token, lastUsedAt = recent)
            SessionStore.resolve(token) shouldNotBe null
            lastUsed(token) shouldBe recent
        }

        test("a stale session is refreshed") {
            val (_, token) = session()
            val stale = now().minus(5.minutes)
            set(token, lastUsedAt = stale)
            val before = now().minus(1.seconds)
            SessionStore.resolve(token) shouldNotBe null
            (lastUsed(token)!! >= before).shouldBeTrue()
        }

        test("revoked and expired sessions resolve to nobody and are not written") {
            val stale = now().minus(5.minutes)
            val (_, revoked) = session()
            set(revoked, lastUsedAt = stale, revokedAt = now().minus(1.minutes))
            val (_, expired) = session()
            set(expired, lastUsedAt = stale, expiresAt = now().minus(1.seconds))
            SessionStore.resolve(revoked) shouldBe null
            SessionStore.resolve(expired) shouldBe null
            lastUsed(revoked) shouldBe stale
            lastUsed(expired) shouldBe stale
        }

        test("parallel resolves of a stale session both succeed") {
            val (member, token) = session()
            set(token, lastUsedAt = now().minus(5.minutes))
            val before = now().minus(1.seconds)
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results =
                    (1..2)
                        .map {
                            pool.submit<CurrentMember?> {
                                barrier.await(30, TimeUnit.SECONDS)
                                SessionStore.resolve(token)
                            }
                        }.map { it.get(60, TimeUnit.SECONDS) }
                results.map { it?.memberId } shouldBe listOf(member, member)
                (lastUsed(token)!! >= before).shouldBeTrue()
            } finally {
                pool.shutdownNow()
            }
        }

        // PostgreSQL only: the deterministic form of "the second writer finds the row already fresh and writes nothing".
        if (db is TestDatabase.Postgres) {
            test("a resolve that waited behind a concurrent touch writes nothing") {
                val (member, token) = session()
                set(token, lastUsedAt = now().minus(5.minutes))
                // Distinct from anything resolve() would write: a fresh value that lies clearly before its `now`.
                val other = now().minus(20.seconds)
                val pool = Executors.newSingleThreadExecutor()
                try {
                    var resolved: java.util.concurrent.Future<CurrentMember?>? = null
                    transaction {
                        SessionTable.update({ SessionTable.tokenHash eq SessionTokens.hash(token) }) { it[lastUsedAt] = other }
                        resolved = pool.submit<CurrentMember?> { SessionStore.resolve(token) }
                        db.db.awaitLockWaiter(queryFragment = "session")
                    }
                    resolved!!.get(60, TimeUnit.SECONDS)?.memberId shouldBe member
                    lastUsed(token) shouldBe other
                } finally {
                    pool.shutdownNow()
                }
            }
        }

        test("the online tile counts a freshly resolved session as active") {
            val (_, token) = session()
            val before =
                OnlineSessionCounts
                    .count(now())
                    .first.total
            SessionStore.resolve(token) shouldNotBe null
            OnlineSessionCounts
                .count(now())
                .first.total shouldBe before + 1
        }
    })
