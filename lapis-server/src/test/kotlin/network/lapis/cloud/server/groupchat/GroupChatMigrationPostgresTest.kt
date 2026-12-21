package network.lapis.cloud.server.groupchat

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.380 -- the V195 -> V196 upgrade on a real PostgreSQL (`postgresTest`). */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class GroupChatMigrationPostgresTest : GroupChatMigrationScenarios(TestDatabase.Postgres())
