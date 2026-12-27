package network.lapis.cloud.server.accounting

import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.IsolatedH2Database
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

/** A private H2 database as Exposed's default for the duration of the spec; unregistered again so no later spec sees it. */
private class PrivateH2 : ScenarioDatabase {
    private var previous: Database? = null
    private var own: Database? = null

    override fun activate() {
        DatabaseConfig.connect()
        previous = TransactionManager.defaultDatabase
        val database = IsolatedH2Database.create()
        own = database
        TransactionManager.defaultDatabase = database
    }

    override fun deactivate() {
        TransactionManager.defaultDatabase = previous
        own?.let { TransactionManager.closeAndUnregister(it) }
    }
}

/** V1.9.399 -- H2 has no FOR SHARE, so the two race tests run on PostgreSQL only. */
class FiscalCloseReversalH2Test : FiscalCloseReversalScenarios(PrivateH2(), concurrency = false)
