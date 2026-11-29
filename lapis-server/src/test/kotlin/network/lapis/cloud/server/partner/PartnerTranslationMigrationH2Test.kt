package network.lapis.cloud.server.partner

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.345 -- the V178 -> V179 upgrade on H2 (normal `test` task). */
class PartnerTranslationMigrationH2Test : PartnerTranslationMigrationScenarios(TestDatabase.H2)
