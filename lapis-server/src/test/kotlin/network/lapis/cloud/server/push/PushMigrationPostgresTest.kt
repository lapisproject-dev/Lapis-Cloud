package network.lapis.cloud.server.push

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.379 -- the V194 -> V195 upgrade on a real PostgreSQL (the `postgresTest` task), in a scratch schema. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PushMigrationPostgresTest : PushMigrationScenarios(TestDatabase.Postgres())
