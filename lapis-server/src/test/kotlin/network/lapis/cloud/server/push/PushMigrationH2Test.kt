package network.lapis.cloud.server.push

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.379 -- the V194 -> V195 upgrade on H2 (normal `test` task). */
class PushMigrationH2Test : PushMigrationScenarios(TestDatabase.H2)
