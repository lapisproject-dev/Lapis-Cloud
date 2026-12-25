package network.lapis.cloud.server.security

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.392 -- [SessionHashesReadOnlyScenarios] on H2 (normal `test` task). */
class SessionHashesReadOnlyH2Test : SessionHashesReadOnlyScenarios(TestDatabase.H2)
