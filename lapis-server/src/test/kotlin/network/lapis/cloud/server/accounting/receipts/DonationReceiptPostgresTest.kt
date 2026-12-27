package network.lapis.cloud.server.accounting.receipts

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.accounting.audit.AuditPrivatePostgres
import network.lapis.cloud.server.testdb.PostgresConfigured

/** V1.9.400 -- the receipt register and collective receipts on a real PostgreSQL (`postgresTest`), including the races. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
internal class DonationReceiptPostgresTest : DonationReceiptScenarios(database = AuditPrivatePostgres(), concurrency = true)
