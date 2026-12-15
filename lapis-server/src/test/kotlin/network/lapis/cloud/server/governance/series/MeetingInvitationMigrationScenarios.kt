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
 * V1.9.374 -- `V190__meeting_invitation_mail.sql` on the real upgrade path V189 -> V190, on H2 and on PostgreSQL: the instance switch is off,
 * the NULL-safe slot CHECKs plus the UNIQUE slots keep at most one active and one INITIAL dispatch per Sitzung (a NULL slot is rejected, not
 * waved through), the acknowledgement CHECK bites, the audit CHECK keeps EVERY literal and accepts MEETING_INVITATION, a re-run is a no-op.
 */
abstract class MeetingInvitationMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:mi-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "mimig"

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

        test(
            "V189 -> V190: switch off, NULL-safe slot CHECKs / UNIQUE slots / FKs bite, the audit CHECK keeps every literal, a re-run is a no-op",
        ) {
            flyway("189").migrate()
            val committee = UUID.randomUUID()
            val meeting = UUID.randomUUID()
            val member = UUID.randomUUID()
            exec(
                "INSERT INTO committee (id, name, type, description, active, quorum_percent, created_at) VALUES " +
                    "('$committee', 'MI', 'WORKING_GROUP', 'x', TRUE, 50, TIMESTAMP '2026-01-01 00:00:00')",
            )
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'MI', 'mi-mig-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            exec(
                "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, committee_id) VALUES " +
                    "('$meeting', 'Alt', TIMESTAMP '2026-05-01 19:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00', '$committee')",
            )
            flyway(null).migrate()

            // the instance switch is off and carries no acknowledgement
            scalar("SELECT meeting_invitation_mail_enabled FROM organization_settings") { it.getBoolean(1) } shouldBe false
            scalar("SELECT COUNT(*) FROM organization_settings WHERE meeting_invitation_statute_ack_at IS NULL") { it.getInt(1) } shouldBe 1

            fun dispatch(
                id: UUID = UUID.randomUUID(),
                meetingId: UUID = meeting,
                kind: String = "UPDATE",
                status: String = "QUEUED",
                activeSlot: String = "'$meetingId'",
                initialSlot: String = "NULL",
                clientRequest: UUID = UUID.randomUUID(),
            ) = "INSERT INTO meeting_invitation_dispatch (id, meeting_id, kind, status, active_slot, initial_slot, client_request_id, " +
                "preview_hash, subject, body_text, snapshot_title, snapshot_scheduled_at, snapshot_format, snapshot_agenda_hash, " +
                "recipient_count, skipped_no_address, unverified_count, created_by, created_at) VALUES ('$id', '$meetingId', '$kind', " +
                "'$status', $activeSlot, $initialSlot, '$clientRequest', '${"a".repeat(
                    64,
                )}', 'S', 'B', 'T', TIMESTAMP '2027-01-05 19:00:00', " +
                "'ONLINE', '${"c".repeat(64)}', 1, 0, 0, '$member', TIMESTAMP '2026-01-01 00:00:00')"

            // happy path: one active UPDATE
            rejected(dispatch()) shouldBe false
            // a second active dispatch for the same Sitzung hits the UNIQUE slot
            rejected(dispatch()) shouldBe true
            // QUEUED / SENDING with a NULL active slot must be rejected (a plain CHECK would pass on NULL), also for a fresh Sitzung
            val other = UUID.randomUUID()
            exec(
                "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, committee_id) VALUES " +
                    "('$other', 'Neu', TIMESTAMP '2026-06-01 19:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00', '$committee')",
            )
            rejected(dispatch(meetingId = other, status = "QUEUED", activeSlot = "NULL")) shouldBe true
            rejected(dispatch(meetingId = other, status = "SENDING", activeSlot = "NULL")) shouldBe true
            // an active slot pointing at a different Sitzung is rejected, a DONE row must not hold the slot
            rejected(dispatch(meetingId = other, activeSlot = "'$meeting'")) shouldBe true
            rejected(dispatch(meetingId = other, status = "DONE", activeSlot = "'$other'")) shouldBe true
            // a DONE row with a NULL slot is fine and any number of them may coexist
            rejected(dispatch(meetingId = other, status = "DONE", activeSlot = "NULL")) shouldBe false
            rejected(dispatch(meetingId = other, status = "DONE", activeSlot = "NULL")) shouldBe false

            // INITIAL needs its own slot (NULL rejected), at most one INITIAL per Sitzung, UPDATE must not hold the slot
            rejected(dispatch(meetingId = other, kind = "INITIAL", status = "DONE", activeSlot = "NULL", initialSlot = "NULL")) shouldBe
                true
            rejected(dispatch(meetingId = other, kind = "UPDATE", status = "DONE", activeSlot = "NULL", initialSlot = "'$other'")) shouldBe
                true
            rejected(
                dispatch(meetingId = other, kind = "INITIAL", status = "DONE", activeSlot = "NULL", initialSlot = "'$other'"),
            ) shouldBe false
            rejected(
                dispatch(meetingId = other, kind = "INITIAL", status = "DONE", activeSlot = "NULL", initialSlot = "'$other'"),
            ) shouldBe true
            // kind / status / FK CHECKs and the idempotency key
            rejected(dispatch(meetingId = other, kind = "OTHER", status = "DONE", activeSlot = "NULL")) shouldBe true
            rejected(dispatch(meetingId = other, status = "FAILED", activeSlot = "NULL")) shouldBe true
            val unknownMeeting = UUID.randomUUID()
            rejected(dispatch(meetingId = unknownMeeting, activeSlot = "'$unknownMeeting'")) shouldBe true
            val key = UUID.randomUUID()
            rejected(dispatch(meetingId = other, status = "DONE", activeSlot = "NULL", clientRequest = key)) shouldBe false
            rejected(dispatch(meetingId = other, status = "DONE", activeSlot = "NULL", clientRequest = key)) shouldBe true

            // deliveries: unique per (dispatch, member), status / error-class CHECKs, FKs
            val dispatchId = scalar("SELECT id FROM meeting_invitation_dispatch WHERE meeting_id = '$meeting'") { it.getString(1) }

            fun delivery(
                dispatch: String = dispatchId,
                memberId: UUID = member,
                status: String = "PENDING",
                errorClass: String? = null,
            ) = "INSERT INTO meeting_invitation_delivery (id, dispatch_id, member_id, status, error_class) VALUES " +
                "('${UUID.randomUUID()}', '$dispatch', '$memberId', '$status', ${errorClass?.let { "'$it'" } ?: "NULL"})"
            rejected(delivery()) shouldBe false
            rejected(delivery()) shouldBe true
            rejected(delivery(status = "BOUNCED", memberId = UUID.randomUUID())) shouldBe true
            rejected(delivery(dispatch = UUID.randomUUID().toString())) shouldBe true
            val member2 = UUID.randomUUID()
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member2', 'MI2', 'mi-mig-$member2@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            rejected(delivery(memberId = member2, status = "FAILED", errorClass = "NOPE")) shouldBe true
            rejected(delivery(memberId = member2, status = "FAILED", errorClass = "PERMANENT")) shouldBe false

            // organization_settings: acknowledgement at/by together; switch on only with acknowledgement
            rejected("UPDATE organization_settings SET meeting_invitation_mail_enabled = TRUE") shouldBe true
            rejected("UPDATE organization_settings SET meeting_invitation_statute_ack_at = TIMESTAMP '2026-12-01 10:00:00'") shouldBe true
            rejected(
                "UPDATE organization_settings SET meeting_invitation_statute_ack_at = TIMESTAMP '2026-12-01 10:00:00', " +
                    "meeting_invitation_statute_ack_by = '$member', meeting_invitation_mail_enabled = TRUE",
            ) shouldBe false

            // audit_log_entry.entity_type: EVERY literal of the enum (old and MEETING_INVITATION) is accepted, a foreign one is not
            fun auditInsert(entityType: String) =
                "INSERT INTO audit_log_entry (id, sequence_number, occurred_at, entity_type, entity_id, action, entry_hash) VALUES " +
                    "('${UUID.randomUUID()}', ${System.nanoTime()}, TIMESTAMP '2026-11-05 10:00:00', '$entityType', " +
                    "'${UUID.randomUUID()}', 'UPDATE', '${"b".repeat(64)}')"
            AuditEntityType.entries.forEach { rejected(auditInsert(it.name)) shouldBe false }
            AuditEntityType.entries.map { it.name }.contains("MEETING_INVITATION") shouldBe true
            rejected(auditInsert("NOT_A_REAL_ENTITY")) shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
