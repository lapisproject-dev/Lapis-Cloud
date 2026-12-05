package network.lapis.cloud.server.partner

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.357 -- the V183 -> V184 upgrade on H2. */
class PartnerCountryMigrationH2Test : PartnerCountryMigrationScenarios(TestDatabase.H2)
