package network.lapis.cloud.server.notice

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.396 -- the same scenarios against a real PostgreSQL. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class DecisionNotificationPostgresTest : DecisionNotificationScenarios(TestDatabase.Postgres())
