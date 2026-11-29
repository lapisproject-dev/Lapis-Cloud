package network.lapis.cloud.server.carpool

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.347 -- the V180 -> V181 upgrade on H2 (normal `test` task). */
class CarpoolTranslationMigrationH2Test : CarpoolTranslationMigrationScenarios(TestDatabase.H2)
