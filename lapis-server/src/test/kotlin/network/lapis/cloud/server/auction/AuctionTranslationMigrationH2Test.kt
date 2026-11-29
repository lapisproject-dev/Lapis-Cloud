package network.lapis.cloud.server.auction

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.346 -- the V179 -> V180 upgrade on H2 (normal `test` task). */
class AuctionTranslationMigrationH2Test : AuctionTranslationMigrationScenarios(TestDatabase.H2)
