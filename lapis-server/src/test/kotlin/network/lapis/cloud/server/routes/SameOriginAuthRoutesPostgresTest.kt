package network.lapis.cloud.server.routes

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** Postgres lane of [SameOriginAuthRoutesScenarios]. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class SameOriginAuthRoutesPostgresTest : SameOriginAuthRoutesScenarios(TestDatabase.Postgres())
