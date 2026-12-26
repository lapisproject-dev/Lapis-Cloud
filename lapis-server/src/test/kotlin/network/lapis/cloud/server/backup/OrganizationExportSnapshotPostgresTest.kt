package network.lapis.cloud.server.backup

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.audit.AuditChainVerifier
import network.lapis.cloud.server.testdb.PostgresConfigured
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class OrganizationExportSnapshotPostgresTest :
    OrganizationExportSnapshotScenarios(
        postgres = true,
        extra = {
            test("rows committed while the export is paused are not in the bundle, writers are not blocked, the bundle restores") {
                val source = newWaveDatabase(true)
                val target = newWaveDatabase(true)
                try {
                    val admin = seedWaveAdmin(source.database)
                    seedConcurrentRows(database = source.database, actor = admin, number = "40001")
                    val paused = CountDownLatch(1)
                    val resume = CountDownLatch(1)
                    var isolation: String? = null
                    var openBackends = 0L
                    var bundle: java.io.File? = null
                    val exporter =
                        thread {
                            bundle =
                                exportBundle(database = source.database, actor = admin) { table ->
                                    // audit_log_chain_state is the first of the audit tables; every parent table of the new rows is earlier or later.
                                    if (table == "audit_log_chain_state") {
                                        transaction(source.database) {
                                            isolation =
                                                exec("SHOW transaction_isolation") { rs ->
                                                    rs.next()
                                                    rs.getString(1)
                                                }
                                        }
                                        openBackends =
                                            transaction(source.database) {
                                                exec(
                                                    "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() " +
                                                        "AND xact_start IS NOT NULL AND pid <> pg_backend_pid()",
                                                ) { rs ->
                                                    rs.next()
                                                    rs.getLong(1)
                                                }!!
                                            }
                                        paused.countDown()
                                        resume.await(60, TimeUnit.SECONDS)
                                    }
                                }
                        }
                    paused.await(60, TimeUnit.SECONDS) shouldBe true
                    // Commits while the export is paused: it returns, so nothing blocked it.
                    seedConcurrentRows(database = source.database, actor = admin, number = "40002")
                    resume.countDown()
                    exporter.join(120_000)

                    // The hook runs on the export thread, where transaction {} re-uses the open snapshot transaction.
                    isolation shouldBe "repeatable read"
                    openBackends shouldBe 0L
                    val result = bundle!!
                    bundleRows(bundle = result, table = "journal_entry").size shouldBe 1
                    bundleRows(bundle = result, table = "chat_group_message").size shouldBe 1
                    bundleRows(bundle = result, table = "audit_log_entry").size shouldBe 1
                    bundleRows(
                        bundle = result,
                        table = "audit_log_chain_state",
                    ).single().getValue("last_sequence_number").toString() shouldBe
                        "1"
                    restoreService(database = target.database).restore(actor = admin, bundleFile = result)
                    transaction(target.database) { AuditChainVerifier.verifyAll().valid } shouldBe true

                    // The pooled connection is back to its defaults.
                    repeat(12) {
                        transaction(source.database) {
                            exec("SHOW transaction_isolation") { rs ->
                                rs.next()
                                rs.getString(1)
                            } shouldBe "read committed"
                            exec("SHOW transaction_read_only") { rs ->
                                rs.next()
                                rs.getString(1)
                            } shouldBe "off"
                        }
                    }
                } finally {
                    source.close()
                    target.close()
                }
            }
        },
    )
