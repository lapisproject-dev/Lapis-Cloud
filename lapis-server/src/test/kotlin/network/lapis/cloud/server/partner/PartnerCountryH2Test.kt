package network.lapis.cloud.server.partner

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.357 -- country cache and origin directory on H2. */
class PartnerCountryH2Test : PartnerCountryScenarios(TestDatabase.H2)
