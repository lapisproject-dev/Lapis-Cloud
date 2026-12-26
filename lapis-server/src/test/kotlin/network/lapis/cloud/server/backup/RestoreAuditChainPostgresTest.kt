package network.lapis.cloud.server.backup

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured

@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class RestoreAuditChainPostgresTest : RestoreAuditChainScenarios(postgres = true)
