package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AuditEntityType
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * V1.9.372 -- `V189__meeting_series.sql` on the real upgrade path V188 -> V189, on H2 and on PostgreSQL: existing Sitzungen become MANUAL,
 * the instance switch is off, the CHECKs / the UNIQUE slot / the FKs bite, the audit CHECK keeps EVERY literal and accepts the two new ones,
 * a re-run is a no-op. On PostgreSQL the upgrade runs in a scratch schema of the spec's own database.
 */
abstract class MeetingSeriesMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:ms-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "msmig"

        beforeSpec {
            db.activate()
            postgres?.db?.rawConnection()?.use { it.createStatement().use { st -> st.execute("CREATE SCHEMA IF NOT EXISTS $schema") } }
        }
        afterSpec { db.deactivate() }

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

        fun rejected(sql: String): Boolean = runCatching { exec(sql) }.isFailure

        fun <T> scalar(
            sql: String,
            read: (java.sql.ResultSet) -> T,
        ): T =
            connected { c ->
                c.createStatement().use { st ->
                    st.executeQuery(sql).use { rs ->
                        rs.next()
                        read(rs)
                    }
                }
            }

        fun count(sql: String): Int = scalar(sql) { it.getInt(1) }

        test(
            "V188 -> V189: backfill, switch off, CHECKs / UNIQUE slot / FKs bite, the audit CHECK keeps every literal, a re-run is a no-op",
        ) {
            flyway("188").migrate()
            val committee = UUID.randomUUID()
            val oldMeeting = UUID.randomUUID()
            val member = UUID.randomUUID()
            exec(
                "INSERT INTO committee (id, name, type, description, active, quorum_percent, created_at) VALUES " +
                    "('$committee', 'MS', 'WORKING_GROUP', 'x', TRUE, 50, TIMESTAMP '2026-01-01 00:00:00')",
            )
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'MS', 'ms-mig-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            exec(
                "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, committee_id) VALUES " +
                    "('$oldMeeting', 'Alt', TIMESTAMP '2026-05-01 19:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00', '$committee')",
            )
            flyway(null).migrate()

            // old Sitzungen are MANUAL, belong to no series, carry no invitation record; the switch is off
            count(
                "SELECT COUNT(*) FROM meeting WHERE id = '$oldMeeting' AND trigger = 'MANUAL' AND series_id IS NULL " +
                    "AND series_slot IS NULL " +
                    "AND notice_deadline IS NULL AND invitation_confirmed_at IS NULL AND invitation_reminder_sent_at IS NULL",
            ) shouldBe 1
            scalar("SELECT meeting_series_enabled FROM organization_settings") { it.getBoolean(1) } shouldBe false

            val series = UUID.randomUUID()

            fun insertSeries(
                id: UUID,
                kind: String = "ORDINARY",
                status: String = "ACTIVE",
                lead: Int = 14,
            ) = "INSERT INTO meeting_series (id, committee_id, kind, title_template, rrule, dtstart, lead_days, " +
                "reminder_days, default_format, " +
                "status, created_at, updated_at) VALUES ('$id', '$committee', '$kind', 'T', 'FREQ=WEEKLY;INTERVAL=1;BYDAY=TU', " +
                "TIMESTAMP '2027-01-05 19:00:00', $lead, 3, 'ONLINE', '$status', TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2026-01-01 00:00:00')"
            rejected(insertSeries(series)) shouldBe false
            rejected(insertSeries(UUID.randomUUID(), kind = "EXTRAORDINARY")) shouldBe true
            rejected(insertSeries(UUID.randomUUID(), status = "DONE")) shouldBe true
            rejected(insertSeries(UUID.randomUUID(), lead = 0)) shouldBe true
            rejected(insertSeries(UUID.randomUUID(), lead = 181)) shouldBe true

            // template items: position 1..30, unique per series, FK
            val item = { id: UUID, pos: Int, owner: UUID ->
                "INSERT INTO meeting_series_template_item (id, series_id, position, title) VALUES ('$id', '$owner', $pos, 'P')"
            }
            rejected(item(UUID.randomUUID(), 1, series)) shouldBe false
            rejected(item(UUID.randomUUID(), 1, series)) shouldBe true
            rejected(item(UUID.randomUUID(), 31, series)) shouldBe true
            rejected(item(UUID.randomUUID(), 2, UUID.randomUUID())) shouldBe true

            // meeting: series_id and series_slot go together; one Sitzung per slot; trigger / channel / confirmation CHECKs
            fun meeting(
                id: UUID,
                set: String,
            ) = "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, committee_id, series_id, series_slot, trigger" +
                set.substringBefore("|") + ") VALUES ('$id', 'S', TIMESTAMP '2027-01-05 19:00:00', 'ONLINE', 'PLANNED', " +
                "TIMESTAMP '2026-01-01 00:00:00', '$committee', " + set.substringAfter("|")
            val slot = "'$series', TIMESTAMP '2027-01-05 19:00:00', 'TURNUS'"
            rejected(meeting(UUID.randomUUID(), "|$slot)")) shouldBe false
            rejected(meeting(UUID.randomUUID(), "|$slot)")) shouldBe true // the same slot twice
            rejected(meeting(UUID.randomUUID(), "|'$series', NULL, 'TURNUS')")) shouldBe true // series without slot
            rejected(meeting(UUID.randomUUID(), "|NULL, TIMESTAMP '2027-01-12 19:00:00', 'TURNUS')")) shouldBe true // slot without series
            rejected(meeting(UUID.randomUUID(), "|'${UUID.randomUUID()}', TIMESTAMP '2027-01-19 19:00:00', 'TURNUS')")) shouldBe true // FK
            rejected(meeting(UUID.randomUUID(), "|NULL, NULL, 'SOMETHING')")) shouldBe true
            rejected(meeting(UUID.randomUUID(), ", invitation_channel|NULL, NULL, 'MANUAL', 'FAX')")) shouldBe true
            rejected(meeting(UUID.randomUUID(), ", invitation_channel|NULL, NULL, 'MANUAL', 'POST')")) shouldBe false
            // invitation_confirmed_at and _by both or neither
            rejected(
                meeting(UUID.randomUUID(), ", invitation_confirmed_at|NULL, NULL, 'MANUAL', TIMESTAMP '2026-12-01 10:00:00')"),
            ) shouldBe
                true
            rejected(
                meeting(
                    UUID.randomUUID(),
                    ", invitation_confirmed_at, invitation_confirmed_by|NULL, NULL, 'MANUAL', TIMESTAMP '2026-12-01 10:00:00', '$member')",
                ),
            ) shouldBe false

            // audit_log_entry.entity_type: EVERY literal of the enum (old and the two new ones) is accepted, a foreign one is not
            fun auditInsert(entityType: String) =
                "INSERT INTO audit_log_entry (id, sequence_number, occurred_at, entity_type, entity_id, action, entry_hash) VALUES " +
                    "('${UUID.randomUUID()}', ${System.nanoTime()}, TIMESTAMP '2026-11-05 10:00:00', '$entityType', " +
                    "'${UUID.randomUUID()}', 'UPDATE', '${"b".repeat(64)}')"
            AuditEntityType.entries.forEach { rejected(auditInsert(it.name)) shouldBe false }
            AuditEntityType.entries.map { it.name }.containsAll(listOf("MEETING", "MEETING_SERIES")) shouldBe true
            rejected(auditInsert("NOT_A_REAL_ENTITY")) shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
