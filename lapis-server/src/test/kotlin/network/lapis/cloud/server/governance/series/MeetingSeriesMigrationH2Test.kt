package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.372 -- the V188 -> V189 upgrade on H2 (normal `test` task). */
class MeetingSeriesMigrationH2Test : MeetingSeriesMigrationScenarios(TestDatabase.H2)
