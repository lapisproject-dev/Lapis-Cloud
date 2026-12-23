package network.lapis.cloud.server.push

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.384 -- [GroupChatPushScenarios] on H2 (normal `test` task). */
class GroupChatPushH2Test : GroupChatPushScenarios(TestDatabase.H2)
