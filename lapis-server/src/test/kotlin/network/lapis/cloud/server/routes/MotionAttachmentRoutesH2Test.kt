package network.lapis.cloud.server.routes

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.369 -- motion attachment route scenarios on H2 (normal `test` task). */
class MotionAttachmentRoutesH2Test : MotionAttachmentRoutesScenarios(TestDatabase.H2)
