package network.lapis.cloud.server.rpc

import network.lapis.cloud.server.testdb.TestDatabase

/** H2 lane of [AuctionServiceTranslationScenarios]. */
class AuctionServiceTranslationH2Test : AuctionServiceTranslationScenarios(TestDatabase.H2)
