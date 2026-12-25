package network.lapis.cloud.server.security

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.392 -- [SessionHashesReadOnlyScenarios] on a real PostgreSQL (`postgresTest`). */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class SessionHashesReadOnlyPostgresTest : SessionHashesReadOnlyScenarios(TestDatabase.Postgres())
