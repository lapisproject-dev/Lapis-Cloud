package network.lapis.cloud.server.governance.proxy

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.402 -- the same scenarios against a real PostgreSQL: the V207/V208 chain, constraints, savepoints. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class DecisionPathsPostgresTest : DecisionPathsScenarios(TestDatabase.Postgres())
