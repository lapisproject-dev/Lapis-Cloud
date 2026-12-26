package network.lapis.cloud.server.notice

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.396 -- deadlines and notices on H2. */
class DecisionNotificationH2Test : DecisionNotificationScenarios(TestDatabase.H2)
