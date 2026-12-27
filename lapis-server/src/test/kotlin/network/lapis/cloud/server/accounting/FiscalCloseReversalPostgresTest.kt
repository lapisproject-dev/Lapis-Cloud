package network.lapis.cloud.server.accounting

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

private class PrivatePostgres : ScenarioDatabase {
    private val database = TestDatabase.Postgres()

    override fun activate() = database.activate()

    override fun deactivate() = database.deactivate()
}

/** V1.9.399 -- fiscal year close and reversal on a real PostgreSQL (`postgresTest`), including the races. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class FiscalCloseReversalPostgresTest : FiscalCloseReversalScenarios(PrivatePostgres(), concurrency = true)
