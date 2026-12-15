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
 * V1.9.375 -- `V191__meeting_series_triggers.sql` on the real upgrade path V189 -> V191, on H2 and on PostgreSQL: the trigger / replaces / source CHECKs
 * (OR pairs with a nullable trigger) bite, the UNIQUE slots hold, quorum relief and the agenda-item next-meeting CHECKs bite, the minority pair CHECK
 * bites, one OPEN minority request per slot, one support per member (a NULL member does not collide), the audit CHECK keeps every literal, a re-run
 * is a no-op.
 */
abstract class MeetingSeriesTriggersMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:mst-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "mstmig"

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
            "V189 -> V191: trigger / replacement / relief / agenda / minority CHECKs and UNIQUE slots bite, the audit CHECK keeps every literal",
        ) {
            flyway("189").migrate()
            val committee = UUID.randomUUID()
            val member = UUID.randomUUID()
            val series = UUID.randomUUID()
            exec(
                "INSERT INTO committee (id, name, type, description, active, quorum_percent, created_at) VALUES " +
                    "('$committee', 'ST', 'WORKING_GROUP', 'x', TRUE, 50, TIMESTAMP '2026-01-01 00:00:00')",
            )
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'ST', 'st-mig-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            exec(
                "INSERT INTO meeting_series (id, committee_id, kind, title_template, rrule, " +
                    "dtstart, lead_days, reminder_days, default_format, " +
                    "status, created_at, updated_at) VALUES ('$series', '$committee', 'ORDINARY', 'T', 'FREQ=MONTHLY', " +
                    "TIMESTAMP '2026-01-01 19:00:00', 30, 3, 'ONLINE', 'ACTIVE', TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2026-01-01 00:00:00')",
            )
            val legacy = UUID.randomUUID()
            exec(
                "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, committee_id, trigger) VALUES " +
                    "('$legacy', 'Alt', TIMESTAMP '2026-05-01 19:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00', '$committee', 'TURNUS')",
            )
            flyway(null).migrate()

            // defaults of the new columns, existing rows untouched
            scalar("SELECT quorum_relief FROM meeting WHERE id = '$legacy'") { it.getBoolean(1) } shouldBe false
            scalar("SELECT quorum_relief_on_repeat FROM meeting_series WHERE id = '$series'") { it.getBoolean(1) } shouldBe false

            fun meeting(
                trigger: String? = null,
                replaces: String? = null,
                source: String? = null,
                relief: Boolean = false,
                reliefNoticeAt: String? = null,
            ): String {
                fun q(v: String?) = v?.let { "'$it'" } ?: "NULL"
                return "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, " +
                    "committee_id, trigger, replaces_meeting_id, " +
                    "trigger_source_id, quorum_relief, quorum_relief_notice_confirmed_at) VALUES ('${UUID.randomUUID()}', 'M', " +
                    "TIMESTAMP '2027-01-05 19:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00', '$committee', ${q(trigger)}, " +
                    "${q(replaces)}, ${q(source)}, $relief, ${reliefNoticeAt?.let { "TIMESTAMP '$it'" } ?: "NULL"})"
            }
            val ref = { UUID.randomUUID().toString() }
            // the new trigger literals are accepted with the matching reference, the old ones still are; an unknown one is not
            rejected(meeting(trigger = "NEXT_MEETING_DECISION", source = ref())) shouldBe false
            rejected(meeting(trigger = "MINORITY_REQUEST", source = ref())) shouldBe false
            rejected(meeting(trigger = "POSTPONEMENT", replaces = ref())) shouldBe false
            rejected(meeting(trigger = "REPLACEMENT", replaces = ref())) shouldBe false
            rejected(meeting(trigger = "MANUAL")) shouldBe false
            rejected(meeting(trigger = null)) shouldBe false
            rejected(meeting(trigger = "NOPE")) shouldBe true
            // an NEXT_MEETING_DECISION / MINORITY_REQUEST without a source, and a source on a foreign trigger, are rejected
            rejected(meeting(trigger = "NEXT_MEETING_DECISION")) shouldBe true
            rejected(meeting(trigger = "MINORITY_REQUEST")) shouldBe true
            rejected(meeting(trigger = "MANUAL", source = ref())) shouldBe true
            rejected(meeting(trigger = null, source = ref())) shouldBe true
            // the same for the replaced Sitzung
            rejected(meeting(trigger = "POSTPONEMENT")) shouldBe true
            rejected(meeting(trigger = "QUORUM_FAILED")) shouldBe true
            rejected(meeting(trigger = "TURNUS", replaces = ref())) shouldBe true
            rejected(meeting(trigger = null, replaces = ref())) shouldBe true
            // at most one replacement / one follow-up per source (lost race = unique violation)
            val replaced = ref()
            rejected(meeting(trigger = "QUORUM_FAILED", replaces = replaced)) shouldBe false
            rejected(meeting(trigger = "POSTPONEMENT", replaces = replaced)) shouldBe true
            val source = ref()
            rejected(meeting(trigger = "MINORITY_REQUEST", source = source)) shouldBe false
            rejected(meeting(trigger = "NEXT_MEETING_DECISION", source = source)) shouldBe true
            // quorum relief only on QUORUM_FAILED; the notice confirmation only with relief
            rejected(meeting(trigger = "QUORUM_FAILED", replaces = ref(), relief = true)) shouldBe false
            rejected(meeting(trigger = "POSTPONEMENT", replaces = ref(), relief = true)) shouldBe true
            rejected(meeting(trigger = null, relief = true)) shouldBe true
            rejected(
                meeting(trigger = "QUORUM_FAILED", replaces = ref(), relief = true, reliefNoticeAt = "2026-12-01 10:00:00"),
            ) shouldBe false
            rejected(meeting(trigger = "QUORUM_FAILED", replaces = ref(), relief = false, reliefNoticeAt = "2026-12-01 10:00:00")) shouldBe
                true

            // agenda_item: kind CHECK, the next-meeting fields only on NEXT_MEETING, NEXT_MEETING needs a time, outcome CHECK
            val agendaMeeting = UUID.randomUUID()
            exec(
                "INSERT INTO meeting (id, title, scheduled_at, format, status, created_at, committee_id) VALUES " +
                    "('$agendaMeeting', 'A', TIMESTAMP '2027-02-05 19:00:00', 'ONLINE', 'PLANNED', TIMESTAMP '2026-01-01 00:00:00', '$committee')",
            )

            var position = 0

            fun agenda(
                kind: String = "REGULAR",
                nextAt: String? = null,
                outcome: String? = null,
                result: String? = null,
            ): String {
                fun q(v: String?) = v?.let { "'$it'" } ?: "NULL"
                return "INSERT INTO agenda_item (id, position, title, meeting_id, kind, next_meeting_at, next_meeting_outcome, " +
                    "next_meeting_result_id) VALUES ('${UUID.randomUUID()}', ${++position}, 'P', '$agendaMeeting', '$kind', " +
                    "${nextAt?.let { "TIMESTAMP '$it'" } ?: "NULL"}, ${q(outcome)}, ${q(result)})"
            }
            rejected(agenda()) shouldBe false
            rejected(agenda(kind = "ELECTION_PREP")) shouldBe false
            rejected(agenda(kind = "NEXT_MEETING", nextAt = "2027-03-05 19:00:00")) shouldBe false
            rejected(agenda(kind = "NEXT_MEETING", nextAt = "2027-03-05 19:00:00", outcome = "CREATED", result = ref())) shouldBe false
            rejected(agenda(kind = "NEXT_MEETING")) shouldBe true
            rejected(agenda(kind = "NEXT_MEETING", nextAt = "2027-03-05 19:00:00", outcome = "NOPE")) shouldBe true
            rejected(agenda(kind = "REGULAR", nextAt = "2027-03-05 19:00:00")) shouldBe true
            rejected(agenda(kind = "ELECTION_PREP", outcome = "MOVED")) shouldBe true
            rejected(agenda(kind = "REGULAR", result = ref())) shouldBe true
            rejected(agenda(kind = "OTHER")) shouldBe true

            // meeting_series: minority percent / days / pair, term lead
            fun seriesUpdate(set: String) = "UPDATE meeting_series SET $set WHERE id = '$series'"
            rejected(seriesUpdate("minority_quorum_percent = 20, minority_deadline_days = 30")) shouldBe false
            rejected(seriesUpdate("minority_quorum_percent = NULL, minority_deadline_days = NULL")) shouldBe false
            rejected(seriesUpdate("minority_quorum_percent = 20")) shouldBe true
            rejected(seriesUpdate("minority_deadline_days = 30")) shouldBe true
            rejected(seriesUpdate("minority_quorum_percent = 0, minority_deadline_days = 30")) shouldBe true
            rejected(seriesUpdate("minority_quorum_percent = 101, minority_deadline_days = 30")) shouldBe true
            rejected(seriesUpdate("minority_quorum_percent = 20, minority_deadline_days = 181")) shouldBe true
            rejected(seriesUpdate("term_election_lead_days = 6")) shouldBe true
            rejected(seriesUpdate("term_election_lead_days = 366")) shouldBe true
            rejected(seriesUpdate("term_election_lead_days = 90")) shouldBe false

            // minority request: status CHECK, open slot only while OPEN (and UNIQUE), reached / fulfilled consistency, required >= 1
            fun request(
                status: String = "OPEN",
                slot: String? = "'$committee:$member'",
                requiredCount: Int = 2,
                reachedAt: String? = null,
                fulfilledMeeting: String? = null,
                id: UUID = UUID.randomUUID(),
            ) = "INSERT INTO meeting_minority_request (id, committee_id, series_id, title, status, " +
                "open_slot, required_count, electorate_count, " +
                "created_by, created_at, expires_on, reached_at, " +
                "fulfilled_meeting_id) VALUES ('$id', '$committee', '$series', 'R', '$status', " +
                "${slot ?: "NULL"}, $requiredCount, 10, '$member', TIMESTAMP '2026-01-01 00:00:00', DATE '2027-01-01', " +
                "${reachedAt?.let { "TIMESTAMP '$it'" } ?: "NULL"}, ${fulfilledMeeting?.let { "'$it'" } ?: "NULL"})"
            val firstRequest = UUID.randomUUID()
            rejected(request(id = firstRequest)) shouldBe false
            rejected(request()) shouldBe true // the second OPEN request of the same slot
            rejected(request(slot = "'$committee:other'")) shouldBe false
            rejected(request(slot = null)) shouldBe true // OPEN needs a slot
            rejected(request(status = "WITHDRAWN", slot = "'$committee:$member'")) shouldBe true // closed must not hold the slot
            rejected(request(status = "WITHDRAWN", slot = null)) shouldBe false
            rejected(request(status = "WITHDRAWN", slot = null)) shouldBe false // any number of closed ones
            rejected(request(status = "EXPIRED", slot = null)) shouldBe false
            rejected(request(status = "NOPE", slot = null)) shouldBe true
            rejected(request(slot = "'$committee:x'", requiredCount = 0)) shouldBe true
            rejected(request(status = "REACHED", slot = null)) shouldBe true // REACHED needs reached_at
            rejected(request(status = "REACHED", slot = null, reachedAt = "2026-06-01 10:00:00")) shouldBe false
            rejected(request(status = "FULFILLED", slot = null, reachedAt = "2026-06-01 10:00:00")) shouldBe true // needs the meeting
            rejected(request(status = "FULFILLED", slot = null, reachedAt = "2026-06-01 10:00:00", fulfilledMeeting = ref())) shouldBe false
            rejected(request(status = "EXPIRED", slot = null, fulfilledMeeting = ref())) shouldBe true // only FULFILLED carries the meeting

            // supports: one per (request, member), a NULL (erased) member does not collide, FKs bite
            fun support(
                requestId: UUID = firstRequest,
                memberId: String? = member.toString(),
            ) = "INSERT INTO meeting_minority_support (id, request_id, member_id, " +
                "created_at) VALUES ('${UUID.randomUUID()}', '$requestId', " +
                "${memberId?.let { "'$it'" } ?: "NULL"}, TIMESTAMP '2026-01-02 00:00:00')"
            rejected(support()) shouldBe false
            rejected(support()) shouldBe true
            rejected(support(memberId = null)) shouldBe false
            rejected(support(memberId = null)) shouldBe false
            rejected(support(memberId = UUID.randomUUID().toString())) shouldBe true
            rejected(support(requestId = UUID.randomUUID())) shouldBe true

            // term notice: one per (series, term end), series FK
            fun notice(
                seriesId: UUID = series,
                termEnd: String = "2027-06-30",
            ) = "INSERT INTO meeting_series_term_notice (id, series_id, term_end, " +
                "created_at) VALUES ('${UUID.randomUUID()}', '$seriesId', " +
                "DATE '$termEnd', TIMESTAMP '2026-01-01 00:00:00')"
            rejected(notice()) shouldBe false
            rejected(notice()) shouldBe true
            rejected(notice(termEnd = "2028-06-30")) shouldBe false
            rejected(notice(seriesId = UUID.randomUUID())) shouldBe true

            // audit_log_entry.entity_type: EVERY literal of the enum (old and MEETING_MINORITY_REQUEST) is accepted, a foreign one is not
            fun auditInsert(entityType: String) =
                "INSERT INTO audit_log_entry (id, sequence_number, occurred_at, entity_type, entity_id, action, entry_hash) VALUES " +
                    "('${UUID.randomUUID()}', ${System.nanoTime()}, TIMESTAMP '2026-11-05 10:00:00', '$entityType', " +
                    "'${UUID.randomUUID()}', 'UPDATE', '${"b".repeat(64)}')"
            AuditEntityType.entries.forEach { rejected(auditInsert(it.name)) shouldBe false }
            AuditEntityType.entries.map { it.name }.contains("MEETING_MINORITY_REQUEST") shouldBe true
            rejected(auditInsert("NOT_A_REAL_ENTITY")) shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
