package network.lapis.cloud.server.backup

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured

/** V1.9.405 -- the restored overdue written resolution on a real PostgreSQL. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class WrittenResolutionRestoreDeadlinePostgresTest : WrittenResolutionRestoreDeadlineScenarios(postgres = true)
