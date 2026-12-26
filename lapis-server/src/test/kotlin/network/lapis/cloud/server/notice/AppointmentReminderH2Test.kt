package network.lapis.cloud.server.notice

import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.396 -- appointment reminders on H2. */
class AppointmentReminderH2Test : AppointmentReminderScenarios(TestDatabase.H2)
