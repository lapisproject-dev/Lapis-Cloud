package network.lapis.cloud.server.security

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.TimeZone
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.rpc.MemberStatisticsFixtures
import network.lapis.cloud.server.security.OnlineSessionCountsSupport.minus
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.392 (PERF-13) -- [SessionStore.activeMemberSessionHashesReadOnly] on H2 and on PostgreSQL. */
abstract class SessionHashesReadOnlyScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fixtures = MemberStatisticsFixtures()

        beforeSpec { db.activate() }
        installLaneGuards(db = db)
        afterEach {
            transaction { SessionTable.deleteWhere { SessionTable.memberId inList fixtures.memberIds } }
            fixtures.cleanUp()
        }
        afterSpec { db.deactivate() }

        fun session(status: MemberStatus = MemberStatus.ACTIVE): String {
            val member = fixtures.member(role = AccountRole.MEMBER, status = status)
            return SessionTokens.hash(SessionStore.createSession(member).rawToken)
        }

        fun active(hashes: Collection<String>): Set<String> = transaction { SessionStore.activeMemberSessionHashesReadOnly(hashes) }

        test("revoked, expired, unknown and not ACTIVE sessions are left out") {
            val good = session()
            val past = DbClock.nowLocalDateTime(TimeZone.UTC).minus(1.minutes)
            val revoked = session()
            val expired = session()
            transaction {
                SessionTable.update({ SessionTable.tokenHash eq revoked }) { it[revokedAt] = past }
                SessionTable.update({ SessionTable.tokenHash eq expired }) { it[expiresAt] = past }
            }
            val others = MemberStatus.entries.filter { it != MemberStatus.ACTIVE }.map { session(it) }
            val unknown = SessionTokens.hash(Uuid.random().toString())
            active(listOf(good, revoked, expired, unknown) + others) shouldBe setOf(good)
        }

        test("more hashes than one statement takes are all checked, and nothing is written") {
            val real = (1..3).map { session() }
            val filler = (1..1200).map { "unknown-$it" }
            // one real hash in each chunk of 500
            val all = listOf(real[0]) + filler.take(700) + real[1] + filler.drop(700) + real[2]
            active(all) shouldBe real.toSet()
            transaction {
                SessionTable
                    .selectAll()
                    .where { SessionTable.tokenHash inList real }
                    .map { it[SessionTable.lastUsedAt] }
            } shouldBe listOf(null, null, null)
        }

        test("an empty set asks nothing and returns nothing") {
            active(emptyList()) shouldBe emptySet()
        }

        test("it refuses to run without an open transaction") {
            shouldThrow<IllegalStateException> { SessionStore.activeMemberSessionHashesReadOnly(listOf("x")) }
        }
    })
