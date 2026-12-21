package network.lapis.cloud.server.groupchat

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.380 -- the V195 -> V196 upgrade on H2 (normal `test` task). */
class GroupChatMigrationH2Test : GroupChatMigrationScenarios(TestDatabase.H2)
