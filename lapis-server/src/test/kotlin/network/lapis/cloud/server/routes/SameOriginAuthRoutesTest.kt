package network.lapis.cloud.server.routes

import network.lapis.cloud.server.testdb.TestDatabase

/** H2 lane of [SameOriginAuthRoutesScenarios]. */
class SameOriginAuthRoutesTest : SameOriginAuthRoutesScenarios(TestDatabase.H2)
