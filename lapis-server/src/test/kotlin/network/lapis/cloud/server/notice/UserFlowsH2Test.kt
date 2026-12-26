package network.lapis.cloud.server.notice

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.397 -- refusals, attendance batch and throttle on H2. */
class UserFlowsH2Test : UserFlowsScenarios(TestDatabase.H2)
