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
 * V1.9.378 -- `V194__member_invitation_mail_consent.sql` on the real upgrade path V193 -> V194, on H2 and on PostgreSQL: consent is required and
 * online consents do not count, the ledger CHECKs and the UNIQUE slot bite, the audit CHECK keeps EVERY literal, a re-run is a no-op.
 */
abstract class InvitationConsentMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:ic-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "icmig"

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

        test("V193 -> V194: defaults are strict, the ledger constraints bite, the audit CHECK keeps every literal, a re-run is a no-op") {
            flyway("193").migrate()
            val member = UUID.randomUUID()
            val other = UUID.randomUUID()
            listOf(member, other).forEach {
                exec(
                    "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                        "('$it', 'IC', 'ic-mig-$it@example.org', 'ACTIVE', DATE '2026-01-01')",
                )
            }
            flyway(null).migrate()

            scalar("SELECT meeting_invitation_consent_required FROM organization_settings") { it.getBoolean(1) } shouldBe true
            scalar("SELECT meeting_invitation_consent_online_accepted FROM organization_settings") { it.getBoolean(1) } shouldBe false

            fun consent(
                memberId: UUID = member,
                evidence: String = "WRITTEN_ON_FILE",
                revokedAt: String = "NULL",
                revokedBy: String = "NULL",
                revocation: String = "NULL",
                slot: String = "'$memberId'",
            ) = "INSERT INTO member_invitation_mail_consent (id, member_id, address, evidence, granted_on, recorded_at, recorded_by, " +
                "revoked_at, revoked_by, revocation_evidence, active_member_id) VALUES ('${UUID.randomUUID()}', '$memberId', " +
                "'a@example.org', '$evidence', DATE '2026-05-01', TIMESTAMP '2026-05-01 10:00:00', '$member', $revokedAt, $revokedBy, " +
                "$revocation, $slot)"
            rejected(consent()) shouldBe false
            // one active row per member
            rejected(consent()) shouldBe true
            // an active row must hold its own slot, a revoked one none (NULL-safe)
            rejected(consent(memberId = other, slot = "NULL")) shouldBe true
            rejected(consent(memberId = other, slot = "'$member'")) shouldBe true
            val revoked = "TIMESTAMP '2026-05-02 10:00:00'"
            val evidence = "'SELF_ONLINE'"
            rejected(consent(memberId = other, revokedAt = revoked, revokedBy = "'$other'", revocation = evidence)) shouldBe true
            repeat(2) {
                rejected(
                    consent(memberId = other, revokedAt = revoked, revokedBy = "'$other'", revocation = evidence, slot = "NULL"),
                ) shouldBe false
            }
            // revocation columns come together, evidence is a known literal, the member must exist
            rejected(consent(memberId = other, revokedAt = revoked, slot = "NULL")) shouldBe true
            rejected(consent(memberId = other, evidence = "PHONE")) shouldBe true
            rejected(consent(memberId = UUID.randomUUID())) shouldBe true

            fun auditInsert(entityType: String) =
                "INSERT INTO audit_log_entry (id, sequence_number, occurred_at, entity_type, entity_id, action, entry_hash) VALUES " +
                    "('${UUID.randomUUID()}', ${System.nanoTime()}, TIMESTAMP '2026-12-05 10:00:00', '$entityType', " +
                    "'${UUID.randomUUID()}', 'UPDATE', '${"b".repeat(64)}')"
            AuditEntityType.entries.forEach { rejected(auditInsert(it.name)) shouldBe false }
            AuditEntityType.entries.map { it.name }.contains("MEMBER_INVITATION_CONSENT") shouldBe true
            rejected(auditInsert("NOT_A_REAL_ENTITY")) shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
