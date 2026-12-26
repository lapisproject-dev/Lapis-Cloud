package network.lapis.cloud.server.notice

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.396 -- push categories, settings, answers and manifest on H2. */
class PushAndSettingsH2Test : PushAndSettingsScenarios(TestDatabase.H2)
