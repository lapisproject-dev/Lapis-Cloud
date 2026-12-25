package network.lapis.cloud.server.ops

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.measureTime

/** V1.9.390 -- /healthz database probe and verdict against the real database (H2 and PostgreSQL). */
abstract class HealthCheckScenarios(
    private val db: TestDatabase,
) : FunSpec({
        beforeSpec { db.activate() }
        afterSpec { db.deactivate() }

        /** Counts connection requests; [gate] (when set) blocks them like an exhausted pool; [failing] simulates a closed pool. */
        class CountingDataSource(
            private val delegate: DataSource,
        ) : DataSource by delegate {
            val requests = AtomicInteger()

            @Volatile var gate: CountDownLatch? = null

            @Volatile var failing = false

            override fun getConnection(): Connection {
                requests.incrementAndGet()
                if (failing) throw java.sql.SQLException("pool is closed")
                gate?.await(30, TimeUnit.SECONDS)
                return delegate.connection
            }
        }

        test("ok with an active database and healthy pollers") {
            val probe = DatabaseProbe(dataSource = { db.dataSource() })
            val live = PollerLiveness(name = "P", expectedInterval = { 10.seconds }).also { it.markStarted() }
            try {
                HealthCheck(db = probe) { listOf(live) }.isHealthy() shouldBe true
            } finally {
                probe.close()
            }
        }

        test("a closed pool is not ok") {
            val ds = CountingDataSource(db.dataSource()).also { it.failing = true }
            val probe = DatabaseProbe(dataSource = { ds })
            try {
                HealthCheck(db = probe) { emptyList() }.isHealthy() shouldBe false
            } finally {
                probe.close()
            }
        }

        test("an exhausted pool answers not ok within timeout + 1 s, and 20 parallel callers cause at most one probe") {
            val ds = CountingDataSource(db.dataSource())
            val gate = CountDownLatch(1)
            ds.gate = gate
            val probe = DatabaseProbe(dataSource = { ds }, timeout = 500.milliseconds, cacheFor = 50.milliseconds)
            val pool = Executors.newFixedThreadPool(20)
            try {
                val took = measureTime { probe.isHealthy() shouldBe false }
                (took < 1500.milliseconds) shouldBe true
                val results = (1..20).map { pool.submit<Boolean> { probe.isHealthy() } }.map { it.get(10, TimeUnit.SECONDS) }
                results.none { it } shouldBe true
                ds.requests.get() shouldBe 1
            } finally {
                gate.countDown()
                pool.shutdownNow()
                probe.close()
            }
        }

        test("a hanging poller or a dead poller make it not ok while the database is healthy") {
            val time = TestTimeSource()
            val probe = DatabaseProbe(dataSource = { db.dataSource() })
            val hanging = PollerLiveness(name = "Hanging", expectedInterval = { 10.seconds }, timeSource = time).also { it.markStarted() }
            val dead = PollerLiveness(name = "Dead", expectedInterval = { 10.seconds }).also { it.markStarted() }
            try {
                time += 1.seconds * 600
                HealthCheck(db = probe) { listOf(hanging) }.isHealthy() shouldBe false
                dead.markDead()
                HealthCheck(db = probe) { listOf(dead) }.isHealthy() shouldBe false
            } finally {
                probe.close()
            }
        }

        test("a caller that arrives while a probe is in flight waits for it and gets its result (not a spurious false)") {
            val ds = CountingDataSource(db.dataSource())
            val gate = CountDownLatch(1)
            ds.gate = gate
            val probe = DatabaseProbe(dataSource = { ds }, timeout = 5.seconds, cacheFor = 30.seconds)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first = pool.submit<Boolean> { probe.isHealthy() }
                while (ds.requests.get() == 0) Thread.sleep(10)
                val second = pool.submit<Boolean> { probe.isHealthy() }
                Thread.sleep(200)
                gate.countDown()
                first.get(10, TimeUnit.SECONDS) shouldBe true
                second.get(10, TimeUnit.SECONDS) shouldBe true
                ds.requests.get() shouldBe 1
            } finally {
                gate.countDown()
                pool.shutdownNow()
                probe.close()
            }
        }

        test("the result is cached: no second database hit within cacheFor") {
            val ds = CountingDataSource(db.dataSource())
            val probe = DatabaseProbe(dataSource = { ds }, cacheFor = 30.seconds)
            try {
                probe.isHealthy() shouldBe true
                probe.isHealthy() shouldBe true
                probe.isHealthy() shouldBe true
                ds.requests.get() shouldBe 1
            } finally {
                probe.close()
            }
        }
    })

class HealthCheckTest : HealthCheckScenarios(TestDatabase.H2)

@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class HealthCheckPostgresTest : HealthCheckScenarios(TestDatabase.Postgres())
