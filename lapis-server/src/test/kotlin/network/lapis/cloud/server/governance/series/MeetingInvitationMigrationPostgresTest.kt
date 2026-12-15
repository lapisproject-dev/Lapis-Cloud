package network.lapis.cloud.server.governance.series

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.374 -- the V189 -> V190 upgrade on a real PostgreSQL (the `postgresTest` task), in a scratch schema. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class MeetingInvitationMigrationPostgresTest : MeetingInvitationMigrationScenarios(TestDatabase.Postgres())
