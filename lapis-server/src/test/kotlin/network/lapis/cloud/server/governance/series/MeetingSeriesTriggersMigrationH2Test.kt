package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.375 -- the V189 -> V191 upgrade on H2 (normal `test` task). */
class MeetingSeriesTriggersMigrationH2Test : MeetingSeriesTriggersMigrationScenarios(TestDatabase.H2)
