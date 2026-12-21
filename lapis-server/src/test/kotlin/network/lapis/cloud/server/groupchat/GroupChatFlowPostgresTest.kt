package network.lapis.cloud.server.groupchat

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.380 -- [GroupChatFlowScenarios] on a real PostgreSQL (`postgresTest`): row locks, savepoints, deadlocks. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class GroupChatFlowPostgresTest : GroupChatFlowScenarios(TestDatabase.Postgres())
