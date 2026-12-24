package network.lapis.cloud.server.governance.series

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.386 -- the meeting chain on a real PostgreSQL (`postgresTest`), including the race on the previous Sitzung. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class MeetingChainPostgresTest : MeetingChainScenarios(TestDatabase.Postgres())
