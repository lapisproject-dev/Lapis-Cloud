package network.lapis.cloud.server.audit

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.backup.newWaveDatabase
import network.lapis.cloud.server.backup.recordAudit
import network.lapis.cloud.server.backup.seedWaveAdmin
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.testdb.PostgresConfigured
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** V1.9.395: a full verification (one REPEATABLE READ snapshot) during parallel audited writes never reports a false break. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class AuditChainVerifyConcurrencyPostgresTest :
    FunSpec({
        test("verification during parallel audited writes is always valid, without deadlocks") {
            val db = newWaveDatabase(true)
            try {
                val admin = seedWaveAdmin(db.database)

                fun deadlocks(): Long =
                    transaction(db.database) {
                        exec("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()") { rs ->
                            rs.next()
                            rs.getLong(1)
                        }!!
                    }
                val before = deadlocks()
                val stop = AtomicBoolean(false)
                val writers =
                    (1..3).map { n ->
                        thread {
                            while (!stop.get()) recordAudit(database = db.database, actor = admin, note = "writer $n")
                        }
                    }
                var verifications = 0
                var invalid = 0
                repeat(60) {
                    val result =
                        transaction(db = db.database, transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ, readOnly = true) {
                            val rows = AuditLogEntryTable.selectAll().orderBy(AuditLogEntryTable.sequenceNumber to SortOrder.ASC).toList()
                            AuditChainVerifier.verify(rows = rows, headCheck = AuditChainVerifier.readChainState())
                        }
                    verifications++
                    if (!result.valid) invalid++
                }
                stop.set(true)
                writers.forEach { it.join() }
                verifications shouldBeGreaterThan 0
                invalid shouldBe 0
                deadlocks() shouldBe before
            } finally {
                db.close()
            }
        }
    })
