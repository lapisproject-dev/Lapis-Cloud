package network.lapis.cloud.server.translation

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** Postgres lane of [PartnerTranslationCleanupScenarios]. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PartnerTranslationCleanupPostgresTest : PartnerTranslationCleanupScenarios(TestDatabase.Postgres())
