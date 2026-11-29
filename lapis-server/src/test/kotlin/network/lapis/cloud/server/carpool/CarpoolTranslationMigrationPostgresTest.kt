package network.lapis.cloud.server.carpool

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.347 -- the V180 -> V181 upgrade on a real PostgreSQL (the `postgresTest` task), in a scratch schema. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class CarpoolTranslationMigrationPostgresTest : CarpoolTranslationMigrationScenarios(TestDatabase.Postgres())
