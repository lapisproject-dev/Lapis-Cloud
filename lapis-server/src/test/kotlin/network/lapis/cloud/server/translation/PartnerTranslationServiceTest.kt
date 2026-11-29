package network.lapis.cloud.server.translation

import network.lapis.cloud.server.testdb.TestDatabase

/** H2 lane of [PartnerTranslationServiceScenarios]. */
class PartnerTranslationServiceTest : PartnerTranslationServiceScenarios(TestDatabase.H2)
