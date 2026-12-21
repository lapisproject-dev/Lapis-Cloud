package network.lapis.cloud.server.push

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.379 -- [PushFlowScenarios] on H2 (normal `test` task). */
class PushFlowH2Test : PushFlowScenarios(TestDatabase.H2)
