package network.lapis.cloud.server.routes

import network.lapis.cloud.server.testdb.TestDatabase

/** H2 lane of [LoginRateLimitScenarios]. */
class LoginRateLimitTest : LoginRateLimitScenarios(TestDatabase.H2)
