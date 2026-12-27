package network.lapis.cloud.server.governance.proxy

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.402 -- the races on a real PostgreSQL (row locks, savepoints, no deadlock). */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class DecisionPathsConcurrencyPostgresTest : DecisionPathsConcurrencyScenarios(TestDatabase.Postgres())
