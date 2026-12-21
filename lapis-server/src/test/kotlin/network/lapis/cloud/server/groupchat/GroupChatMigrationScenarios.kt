package network.lapis.cloud.server.groupchat

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** V1.9.380 -- `V196__group_chat.sql` on the upgrade path V195 -> V196, on H2 and on PostgreSQL. */
abstract class GroupChatMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:groupchat-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "groupchatmig"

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

        test("V195 -> V196: the switch defaults to off, the constraints bite, the audit list keeps its old values, a re-run is a no-op") {
            flyway("195").migrate()
            val a = UUID.randomUUID()
            val b = UUID.randomUUID()
            listOf(a, b).forEach {
                exec(
                    "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                        "('$it', 'Chat', 'chat-mig-$it@example.org', 'ACTIVE', DATE '2026-01-01')",
                )
            }
            flyway(null).migrate()

            connected { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT group_chat_enabled FROM organization_settings").use { rs ->
                        rs.next()
                        rs.getBoolean(1) shouldBe false
                    }
                }
            }

            val at = "TIMESTAMP '2026-12-21 10:00:00'"
            val group = UUID.randomUUID()

            fun group(
                id: UUID = UUID.randomUUID(),
                name: String = "Gruppe",
                createdBy: UUID = a,
            ) = "INSERT INTO chat_group (id, name, created_by, created_at) VALUES ('$id', '$name', '$createdBy', $at)"
            rejected(group(id = group)) shouldBe false
            rejected(group(name = "")) shouldBe true
            rejected(group(name = "   ")) shouldBe true
            rejected(group(name = "x".repeat(101))) shouldBe true
            rejected(group(createdBy = UUID.randomUUID())) shouldBe true

            fun message(
                id: UUID = UUID.randomUUID(),
                kind: String = "TEXT",
                sender: String = "'$a'",
                event: String = "NULL",
                subject: String = "NULL",
                body: String = "'hallo'",
                redacted: String = "NULL",
                redaction: String = "NULL",
            ) = "INSERT INTO chat_group_message (id, group_id, sender_id, kind, system_event, " +
                "subject_member_id, body, sent_at, redacted_at, redaction) " +
                "VALUES ('$id', '$group', $sender, '$kind', $event, $subject, $body, $at, $redacted, $redaction)"
            val textId = UUID.randomUUID()
            rejected(message(id = textId)) shouldBe false
            rejected(message(kind = "IMAGE")) shouldBe true
            rejected(message(sender = "NULL")) shouldBe true
            rejected(message(body = "''")) shouldBe true
            rejected(message(event = "'JOINED'")) shouldBe true
            rejected(message(redaction = "'RETRACTED'")) shouldBe true
            rejected(message(redacted = at, redaction = "'RETRACTED'", body = "'noch Text'")) shouldBe true
            rejected(message(redacted = at, redaction = "'RETRACTED'", body = "''")) shouldBe false
            rejected(message(redacted = at, redaction = "'DELETED'", body = "''")) shouldBe true
            rejected(message(kind = "SYSTEM", sender = "NULL", event = "'JOINED'", subject = "'$a'", body = "''")) shouldBe false
            rejected(message(kind = "SYSTEM", sender = "NULL", event = "'JOINED'", subject = "'$a'", body = "'Text'")) shouldBe true
            rejected(message(kind = "SYSTEM", sender = "NULL", event = "'BANNED'", subject = "'$a'", body = "''")) shouldBe true
            rejected(message(kind = "SYSTEM", sender = "NULL", event = "NULL", subject = "'$a'", body = "''")) shouldBe true

            fun member(
                who: UUID,
                role: String = "MEMBER",
                active: String = "'$group'",
                leftAt: String = "NULL",
                reason: String = "NULL",
                readId: String = "NULL",
                readAt: String = "NULL",
            ) = "INSERT INTO chat_group_member (id, group_id, member_id, role, joined_at, left_at, left_reason, active_group_id, " +
                "last_read_message_id, last_read_sent_at) VALUES ('${UUID.randomUUID()}', '$group', '$who', '$role', $at, $leftAt, " +
                "$reason, $active, $readId, $readAt)"
            rejected(member(a, role = "OWNER")) shouldBe false
            rejected(member(a)) shouldBe true // one OPEN membership per person and group
            rejected(member(a, active = "NULL", leftAt = at, reason = "'LEFT'")) shouldBe false // any number of closed ones
            rejected(member(a, active = "NULL", leftAt = at, reason = "'LEFT'")) shouldBe false
            rejected(member(b, role = "BOSS")) shouldBe true
            rejected(member(b, active = "NULL")) shouldBe true
            rejected(member(b, leftAt = at, reason = "'LEFT'")) shouldBe true
            rejected(member(b, active = "'${UUID.randomUUID()}'")) shouldBe true
            rejected(member(b, active = "NULL", leftAt = at, reason = "'FIRED'")) shouldBe true
            rejected(member(b, readId = "'$textId'")) shouldBe true
            rejected(member(b, readAt = at)) shouldBe true
            rejected(member(b, readId = "'${UUID.randomUUID()}'", readAt = at)) shouldBe true
            rejected(member(b, readId = "'$textId'", readAt = at)) shouldBe false

            fun invitation(
                invitee: UUID = b,
                inviter: UUID = a,
                status: String = "PENDING",
                pending: String = "'$group'",
                responded: String = "NULL",
            ) = "INSERT INTO chat_group_invitation (id, group_id, inviter_id, invitee_id, created_at, " +
                "responded_at, status, pending_group_id) " +
                "VALUES ('${UUID.randomUUID()}', '$group', '$inviter', '$invitee', $at, $responded, '$status', $pending)"
            val c = UUID.randomUUID()
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$c', 'Chat', 'chat-mig-$c@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            rejected(invitation(invitee = c)) shouldBe false
            rejected(invitation(invitee = c)) shouldBe true // one PENDING invitation per person and group
            rejected(invitation(invitee = c, status = "DECLINED", pending = "NULL", responded = at)) shouldBe false
            rejected(invitation(invitee = c, status = "DECLINED", pending = "NULL", responded = at)) shouldBe false
            rejected(invitation(invitee = a, inviter = a)) shouldBe true
            rejected(invitation(invitee = b, status = "MAYBE")) shouldBe true
            rejected(invitation(invitee = b, status = "ACCEPTED", pending = "'$group'", responded = at)) shouldBe true
            rejected(invitation(invitee = b, status = "PENDING", responded = at)) shouldBe true

            fun report(
                reporter: UUID = b,
                reason: String = "SPAM",
                resolvedAt: String = "NULL",
                resolvedBy: String = "NULL",
            ) = "INSERT INTO chat_group_report (id, message_id, reporter_id, reason, created_at, resolved_at, resolved_by) VALUES " +
                "('${UUID.randomUUID()}', '$textId', '$reporter', '$reason', $at, $resolvedAt, $resolvedBy)"
            rejected(report()) shouldBe false
            rejected(report()) shouldBe true
            rejected(report(reporter = c, reason = "RUDE")) shouldBe true
            rejected(report(reporter = c, resolvedAt = at)) shouldBe true
            rejected(report(reporter = c, resolvedAt = at, resolvedBy = "'$a'")) shouldBe false

            // no cascade: neither a group with children nor a message with a report can be deleted
            rejected("DELETE FROM chat_group WHERE id = '$group'") shouldBe true
            rejected("DELETE FROM chat_group_message WHERE id = '$textId'") shouldBe true

            // the audit list: the new value is accepted, an old one still is, a bogus one is not
            fun audit(type: String) =
                "INSERT INTO audit_log_entry (id, entity_type, entity_id, action, occurred_at, " +
                    "sequence_number, previous_entry_hash, entry_hash) " +
                    "VALUES ('${UUID.randomUUID()}', '$type', '${UUID.randomUUID()}', 'CREATE', $at, ${System.nanoTime()}, 'x', 'y')"
            rejected(audit("CHAT_GROUP")) shouldBe false
            run {
                rejected(audit("PUSH_DEVICE_BOGUS")) shouldBe true
                rejected(audit("MEMBER")) shouldBe false
            }

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
