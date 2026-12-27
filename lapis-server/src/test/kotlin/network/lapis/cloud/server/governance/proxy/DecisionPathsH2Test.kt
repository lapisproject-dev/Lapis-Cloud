package network.lapis.cloud.server.governance.proxy

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.402 -- voting proxy and written resolution on H2 (normal `test` task). */
class DecisionPathsH2Test : DecisionPathsScenarios(TestDatabase.H2)
