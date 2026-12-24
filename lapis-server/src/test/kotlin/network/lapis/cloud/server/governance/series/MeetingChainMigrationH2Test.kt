package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.386 -- the V196 -> V197 upgrade on H2 (normal `test` task). */
class MeetingChainMigrationH2Test : MeetingChainMigrationScenarios(TestDatabase.H2)
