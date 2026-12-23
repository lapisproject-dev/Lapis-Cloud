package network.lapis.cloud.server.messaging

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.382 -- [MessagingEventScenarios] on H2 (normal `test` task). */
class MessagingEventH2Test : MessagingEventScenarios(TestDatabase.H2)
