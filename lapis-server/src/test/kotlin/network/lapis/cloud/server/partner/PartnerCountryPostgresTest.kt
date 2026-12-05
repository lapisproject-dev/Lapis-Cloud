package network.lapis.cloud.server.partner

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.357 -- country cache and origin directory on a real PostgreSQL. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PartnerCountryPostgresTest : PartnerCountryScenarios(TestDatabase.Postgres())
