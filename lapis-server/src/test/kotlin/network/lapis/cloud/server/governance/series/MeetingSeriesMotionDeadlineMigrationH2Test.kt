package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.376 -- the V191 -> V192 upgrade on H2 (normal `test` task). */
class MeetingSeriesMotionDeadlineMigrationH2Test : MeetingSeriesMotionDeadlineMigrationScenarios(TestDatabase.H2)
