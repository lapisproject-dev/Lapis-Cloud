package network.lapis.cloud.server.partner

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.357 -- the V183 -> V184 upgrade on a real PostgreSQL, in a scratch schema. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PartnerCountryMigrationPostgresTest : PartnerCountryMigrationScenarios(TestDatabase.Postgres())
