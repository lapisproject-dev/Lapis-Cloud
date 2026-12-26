package network.lapis.cloud.server.notice

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.396 -- the RPC gates on H2. */
class NoticeRpcH2Test : NoticeRpcScenarios(TestDatabase.H2)
