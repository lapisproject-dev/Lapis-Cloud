package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * V1.9.376 -- `V192__meeting_series_motion_deadline_auto_invitation.sql` on the real upgrade path V191 -> V192, on H2 and on PostgreSQL: legacy rows keep
 * their meaning (no deadline, auto off, buffer 2, created_by kept), the CHECKs bite (motion days 1..90, buffer 0..14, auto needs a notice period,
 * automatic <=> created_by NULL), a re-run is a no-op. On PostgreSQL the upgrade runs in a scratch schema of the spec's own database.
 */
abstract class MeetingSeriesMotionDeadlineMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:msd-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "msdmig"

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

        test("V191 -> V192: legacy rows keep their meaning, the CHECKs bite, a re-run is a no-op") {
            flyway("191").migrate()
            val committee = UUID.randomUUID()
            val member = UUID.randomUUID()
            val legacySeries = UUID.randomUUID()
            val legacyMeeting = UUID.randomUUID()
            val legacyDispatch = UUID.randomUUID()
            exec(
                "INSERT INTO committee (id, name, type, description, active, quorum_percent, created_at) VALUES " +
                    "('$committee', 'MD', 'WORKING_GROUP', 'x', TRUE, 50, TIMESTAMP '2026-01-01 00:00:00')",
            )
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'MD', 'md-mig-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )

            fun series(
                id: UUID,
                noticeDays: String = "7",
                extra: String = "",
                values: String = "",
            ): String {
                val ts = "TIMESTAMP '2026-01-01 00:00:00'"
                return "INSERT INTO meeting_series (id, committee_id, kind, title_template, rrule, dtstart, lead_days, " +
                    "notice_days, reminder_days, default_format, status, created_at, updated_at$extra) VALUES " +
                    "('$id', '$committee', 'ORDINARY', 'T', 'FREQ=MONTHLY', TIMESTAMP '2026-01-01 19:00:00', 30, " +
                    "$noticeDays, 3, 'ONLINE', 'ACTIVE', $ts, $ts$values)"
            }
            exec(series(legacySeries))
            exec(
                "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, committee_id, trigger) VALUES " +
                    "('$legacyMeeting', 'Alt', TIMESTAMP '2026-05-01 19:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00', '$committee', 'TURNUS')",
            )

            fun dispatch(
                id: UUID,
                createdBy: String,
                automatic: String? = null,
            ): String {
                val automaticColumn = if (automatic != null) ", automatic" else ""
                val automaticValue = if (automatic != null) ", $automatic" else ""
                return "INSERT INTO meeting_invitation_dispatch (id, meeting_id, kind, status, client_request_id, preview_hash, " +
                    "subject, body_text, snapshot_title, snapshot_scheduled_at, snapshot_format, snapshot_agenda_hash, " +
                    "recipient_count, skipped_no_address, unverified_count, created_by, created_at$automaticColumn) VALUES " +
                    "('$id', '$legacyMeeting', 'UPDATE', 'DONE', '${UUID.randomUUID()}', 'h', 's', 'b', 'T', " +
                    "TIMESTAMP '2026-05-01 19:00:00', 'ONLINE', 'a', 1, 0, 0, $createdBy, TIMESTAMP '2026-01-01 00:00:00'$automaticValue)"
            }
            exec(dispatch(legacyDispatch, createdBy = "'$member'"))

            flyway(null).migrate()

            // legacy rows: no deadline, auto off, default buffer, manual dispatch with its creator
            scalar("SELECT motion_deadline_days FROM meeting_series WHERE id = '$legacySeries'") { it.getObject(1) } shouldBe null
            scalar("SELECT auto_invitation_enabled FROM meeting_series WHERE id = '$legacySeries'") { it.getBoolean(1) } shouldBe false
            scalar("SELECT auto_invitation_buffer_days FROM meeting_series WHERE id = '$legacySeries'") { it.getInt(1) } shouldBe 2
            scalar("SELECT motion_deadline FROM meeting WHERE id = '$legacyMeeting'") { it.getObject(1) } shouldBe null
            scalar("SELECT automatic FROM meeting_invitation_dispatch WHERE id = '$legacyDispatch'") { it.getBoolean(1) } shouldBe false
            scalar("SELECT created_by FROM meeting_invitation_dispatch WHERE id = '$legacyDispatch'") { it.getString(1) } shouldBe
                member.toString()

            // motion days 1..90
            rejected(series(UUID.randomUUID(), extra = ", motion_deadline_days", values = ", 0")) shouldBe true
            rejected(series(UUID.randomUUID(), extra = ", motion_deadline_days", values = ", 91")) shouldBe true
            rejected(series(UUID.randomUUID(), extra = ", motion_deadline_days", values = ", 1")) shouldBe false
            rejected(series(UUID.randomUUID(), extra = ", motion_deadline_days", values = ", 90")) shouldBe false
            // buffer 0..14
            rejected(series(UUID.randomUUID(), extra = ", auto_invitation_buffer_days", values = ", 15")) shouldBe true
            rejected(series(UUID.randomUUID(), extra = ", auto_invitation_buffer_days", values = ", -1")) shouldBe true
            rejected(series(UUID.randomUUID(), extra = ", auto_invitation_buffer_days", values = ", 0")) shouldBe false
            rejected(series(UUID.randomUUID(), extra = ", auto_invitation_buffer_days", values = ", 14")) shouldBe false
            // automatic dispatch needs a notice period
            rejected(series(UUID.randomUUID(), noticeDays = "NULL", extra = ", auto_invitation_enabled", values = ", TRUE")) shouldBe true
            rejected(series(UUID.randomUUID(), noticeDays = "7", extra = ", auto_invitation_enabled", values = ", TRUE")) shouldBe false
            rejected(series(UUID.randomUUID(), noticeDays = "NULL", extra = ", auto_invitation_enabled", values = ", FALSE")) shouldBe false

            // automatic <=> no creator
            rejected(dispatch(UUID.randomUUID(), createdBy = "NULL", automatic = "TRUE")) shouldBe false
            rejected(dispatch(UUID.randomUUID(), createdBy = "'$member'", automatic = "FALSE")) shouldBe false
            rejected(dispatch(UUID.randomUUID(), createdBy = "'$member'", automatic = "TRUE")) shouldBe true
            rejected(dispatch(UUID.randomUUID(), createdBy = "NULL", automatic = "FALSE")) shouldBe true
            rejected(dispatch(UUID.randomUUID(), createdBy = "NULL")) shouldBe true

            // the urgent reason column holds up to 1000 characters
            scalar(
                // only the schema under test: the Postgres lane's database also holds `public.motion` from the other specs
                "SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'motion' AND column_name = 'scheduled_urgent_reason' " +
                    "AND table_schema = '${if (postgres == null) "public" else schema}'",
            ) {
                it.getInt(1)
            } shouldBe 1

            // a re-run is a no-op
            flyway(null).migrate()
            scalar("SELECT auto_invitation_buffer_days FROM meeting_series WHERE id = '$legacySeries'") { it.getInt(1) } shouldBe 2
        }
    })
