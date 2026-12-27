package network.lapis.cloud.server.accounting.audit

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured

private val postgres = AuditPrivatePostgres()

/** V1.9.400 -- the cash audit on a real PostgreSQL (`postgresTest`). */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
internal class CashAuditPostgresTest : CashAuditScenarios(database = postgres::activate, closeDatabase = postgres::deactivate)
