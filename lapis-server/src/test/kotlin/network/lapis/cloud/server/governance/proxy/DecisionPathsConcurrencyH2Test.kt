package network.lapis.cloud.server.governance.proxy

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.402 -- the races on H2. */
class DecisionPathsConcurrencyH2Test : DecisionPathsConcurrencyScenarios(TestDatabase.H2)
