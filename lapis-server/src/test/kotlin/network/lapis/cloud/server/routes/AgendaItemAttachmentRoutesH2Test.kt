package network.lapis.cloud.server.routes

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.377 -- agenda item attachment route scenarios on H2 (normal `test` task). */
class AgendaItemAttachmentRoutesH2Test : AgendaItemAttachmentRoutesScenarios(TestDatabase.H2)
