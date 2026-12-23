package network.lapis.cloud.server.messaging

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.382 -- [MessagingEventScenarios] on a real PostgreSQL (`postgresTest`). */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class MessagingEventPostgresTest : MessagingEventScenarios(TestDatabase.Postgres())
