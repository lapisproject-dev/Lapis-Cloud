package network.lapis.cloud.server.auction

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.346 -- the V179 -> V180 upgrade on a real PostgreSQL (the `postgresTest` task), in a scratch schema. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class AuctionTranslationMigrationPostgresTest : AuctionTranslationMigrationScenarios(TestDatabase.Postgres())
