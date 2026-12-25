package network.lapis.cloud.server.security

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.392 -- [SessionTouchScenarios] on H2 (normal `test` task). */
class SessionTouchH2Test : SessionTouchScenarios(TestDatabase.H2)
