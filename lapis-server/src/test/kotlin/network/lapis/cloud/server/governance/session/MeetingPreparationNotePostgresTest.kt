package network.lapis.cloud.server.governance.session

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase

/** V1.9.387 -- the same scenarios against a real PostgreSQL (the `postgresTest` task): the V198 chain, repeatable, constraints, savepoints, races. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class MeetingPreparationNotePostgresTest : MeetingPreparationNoteScenarios(TestDatabase.Postgres())
