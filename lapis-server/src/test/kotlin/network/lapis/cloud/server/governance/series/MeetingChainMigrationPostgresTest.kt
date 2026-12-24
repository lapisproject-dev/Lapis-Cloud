package network.lapis.cloud.server.governance.series

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.386 -- the V196 -> V197 upgrade on a real PostgreSQL (`postgresTest`). */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class MeetingChainMigrationPostgresTest : MeetingChainMigrationScenarios(TestDatabase.Postgres())
