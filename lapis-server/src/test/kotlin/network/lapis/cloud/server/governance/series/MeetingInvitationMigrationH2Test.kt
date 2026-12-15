package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.374 -- the V189 -> V190 upgrade on H2 (normal `test` task). */
class MeetingInvitationMigrationH2Test : MeetingInvitationMigrationScenarios(TestDatabase.H2)
