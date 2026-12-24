package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.386 -- the meeting chain on H2 (normal `test` task). */
class MeetingChainTest : MeetingChainScenarios(TestDatabase.H2)
