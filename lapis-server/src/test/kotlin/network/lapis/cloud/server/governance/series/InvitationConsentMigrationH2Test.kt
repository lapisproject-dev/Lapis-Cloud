package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.378 -- the V193 -> V194 upgrade on H2 (normal `test` task). */
class InvitationConsentMigrationH2Test : InvitationConsentMigrationScenarios(TestDatabase.H2)
