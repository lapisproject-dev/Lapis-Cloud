package network.lapis.cloud.server.push

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.379 -- [PushFlowScenarios] on a real PostgreSQL (`postgresTest`): SKIP LOCKED claim and insert conflicts. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PushFlowPostgresTest : PushFlowScenarios(TestDatabase.Postgres())
