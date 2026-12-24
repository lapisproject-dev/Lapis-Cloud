package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** V1.9.386 -- `V197__meeting_chain.sql` on the upgrade path V196 -> V197, on H2 and on PostgreSQL. */
abstract class MeetingChainMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:meetingchain-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "meetingchainmig"

        beforeSpec {
            db.activate()
            postgres?.db?.rawConnection()?.use { it.createStatement().use { st -> st.execute("CREATE SCHEMA IF NOT EXISTS $schema") } }
        }

        fun flyway(target: String?): Flyway {
            val configuration =
                if (postgres == null) {
                    Flyway.configure().dataSource(h2Url, "sa", "")
                } else {
                    Flyway.configure().dataSource(postgres.db.jdbcUrl, postgres.db.user, postgres.db.password).schemas(schema)
                }
            configuration.locations("classpath:db/migration")
            if (target != null) configuration.target(target)
            return configuration.load()
        }

        fun <T> connected(block: (Connection) -> T): T {
            val connection =
                if (postgres == null) {
                    DriverManager.getConnection(h2Url, "sa", "")
                } else {
                    DriverManager.getConnection(postgres.db.jdbcUrl, postgres.db.user, postgres.db.password)
                }
            return connection.use {
                if (postgres != null) it.createStatement().use { st -> st.execute("SET search_path TO $schema") }
                block(it)
            }
        }

        fun exec(sql: String) = connected { c -> c.createStatement().use { it.execute(sql) } }

        afterSpec {
            // the named in-memory H2 database lives until its last connection is closed AND DB_CLOSE_DELAY=-1 says never: end it
            // explicitly, or every run of this spec leaves a fully migrated schema on the heap of the shared test JVM.
            if (postgres == null) {
                runCatching { exec("SHUTDOWN") }
            } else {
                runCatching { exec("DROP SCHEMA IF EXISTS $schema CASCADE") }
            }
            db.deactivate()
        }

        fun rejected(sql: String): Boolean = runCatching { exec(sql) }.isFailure

        fun <T> query(
            sql: String,
            read: (java.sql.ResultSet) -> T,
        ): T = connected { c -> c.createStatement().use { st -> st.executeQuery(sql).use { rs -> read(rs) } } }

        test("V196 -> V197: defaults for existing rows, the kind checks bite, the index exists, a re-run is a no-op") {
            flyway("196").migrate()
            val committee = UUID.randomUUID()
            val series = UUID.randomUUID()
            val template = UUID.randomUUID()
            exec(
                "INSERT INTO committee (id, name, type, description, active, quorum_percent, created_at) VALUES " +
                    "('$committee', 'Mig', 'WORKING_GROUP', 'x', TRUE, 50, TIMESTAMP '2026-01-01 00:00:00')",
            )
            exec(
                "INSERT INTO meeting_series (id, committee_id, kind, title_template, rrule, dtstart, lead_days, notice_days, " +
                    "reminder_days, " +
                    "default_format, status, created_at, updated_at) " +
                    "VALUES ('$series', '$committee', 'ORDINARY', 'T', " +
                    "'FREQ=WEEKLY;INTERVAL=1;BYDAY=TU', TIMESTAMP '2027-01-05 19:00:00', 14, 7, 3, 'IN_PERSON', 'ACTIVE', " +
                    "TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2026-01-01 00:00:00')",
            )
            exec("INSERT INTO meeting_series_template_item (id, series_id, position, title) VALUES ('$template', '$series', 1, 'Punkt')")
            flyway(null).migrate()

            query("SELECT other_business_default FROM committee WHERE id = '$committee'") {
                it.next()
                it.getBoolean(1)
            } shouldBe true
            query("SELECT kind FROM meeting_series_template_item WHERE id = '$template'") {
                it.next()
                it.getString(1)
            } shouldBe "REGULAR"

            val meeting = UUID.randomUUID()
            exec(
                "INSERT INTO meeting (id, committee_id, title, scheduled_at, format, status, created_at) VALUES " +
                    "('$meeting', '$committee', 'M', TIMESTAMP '2030-01-01 10:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00')",
            )

            fun item(
                kind: String,
                position: Int,
            ) = "INSERT INTO agenda_item (id, meeting_id, position, title, kind, next_meeting_at) VALUES " +
                "('${UUID.randomUUID()}', '$meeting', $position, 'x', '$kind', " +
                (if (kind == "NEXT_MEETING") "TIMESTAMP '2030-06-01 10:00:00'" else "NULL") + ")"
            rejected(item("FOO", 1)) shouldBe true
            rejected(item("OTHER_BUSINESS", 1)) shouldBe false
            rejected(item("NEXT_MEETING", 2)) shouldBe false
            rejected(item("ELECTION_PREP", 3)) shouldBe false

            fun templateItem(
                kind: String,
                position: Int,
            ) = "INSERT INTO meeting_series_template_item (id, series_id, position, title, kind) VALUES " +
                "('${UUID.randomUUID()}', '$series', $position, 'x', '$kind')"
            rejected(templateItem("NEXT_MEETING", 5)) shouldBe true
            rejected(templateItem("OTHER_BUSINESS", 6)) shouldBe false

            query(
                "SELECT COUNT(*) FROM information_schema.indexes WHERE LOWER(index_name) = 'idx_meeting_previous'".let { h2Sql ->
                    if (postgres ==
                        null
                    ) {
                        h2Sql
                    } else {
                        "SELECT COUNT(*) FROM pg_indexes WHERE indexname = 'idx_meeting_previous' AND schemaname = '$schema'"
                    }
                },
            ) {
                it.next()
                it.getInt(1)
            } shouldBe 1

            // idempotent: the same statements a second time change nothing and raise nothing
            val text =
                MeetingChainMigrationScenarios::class.java
                    .getResourceAsStream(
                        "/db/migration/V197__meeting_chain.sql",
                    )!!
                    .bufferedReader()
                    .readText()
            text
                .lines()
                .filterNot { it.trim().startsWith("--") }
                .joinToString("\n")
                .split(";")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { exec(it) }
            rejected(item("FOO", 9)) shouldBe true
        }
    })
