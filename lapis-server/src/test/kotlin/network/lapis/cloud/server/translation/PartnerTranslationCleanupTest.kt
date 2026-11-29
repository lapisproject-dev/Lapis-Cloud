package network.lapis.cloud.server.translation

import network.lapis.cloud.server.testdb.TestDatabase

/** H2 lane of [PartnerTranslationCleanupScenarios]. */
class PartnerTranslationCleanupTest : PartnerTranslationCleanupScenarios(TestDatabase.H2)
