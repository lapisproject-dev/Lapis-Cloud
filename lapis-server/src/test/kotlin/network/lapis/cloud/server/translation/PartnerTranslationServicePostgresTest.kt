package network.lapis.cloud.server.translation

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** Postgres lane of [PartnerTranslationServiceScenarios]: the partner-row lock and the savepoint insert on the real engine. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PartnerTranslationServicePostgresTest : PartnerTranslationServiceScenarios(TestDatabase.Postgres())
