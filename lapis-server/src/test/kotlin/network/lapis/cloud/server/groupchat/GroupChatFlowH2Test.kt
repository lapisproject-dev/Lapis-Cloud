package network.lapis.cloud.server.groupchat

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.380 -- [GroupChatFlowScenarios] on H2 (normal `test` task). */
class GroupChatFlowH2Test : GroupChatFlowScenarios(TestDatabase.H2)
