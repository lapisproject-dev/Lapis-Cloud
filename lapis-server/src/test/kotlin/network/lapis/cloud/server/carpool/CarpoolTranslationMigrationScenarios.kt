package network.lapis.cloud.server.carpool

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
 * V1.9.347 (T6) -- `V181__carpool_translation.sql` on the real upgrade path V180 -> V181, on H2 and on PostgreSQL: old trips get the safe default
 * (no consent), the instance switch is off, the CHECKs and the FK bite, the audit CHECK keeps EVERY earlier literal and accepts the new one, a
 * re-run is a no-op.
 *
 * On PostgreSQL the upgrade runs in a scratch schema of the spec's own database, so the template database stays migrated.
 */
abstract class CarpoolTranslationMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:t6-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "t6mig"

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

        test("V180 -> V181: defaults are safe, the CHECKs and the FK bite, the audit CHECK keeps every literal, a re-run is a no-op") {
            flyway("180").migrate()
            val member = UUID.randomUUID()
            val posting = UUID.randomUUID()
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'T6', 't6-mig-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            exec(
                "INSERT INTO carpool_posting (id, author_member_id, type, from_place, to_place, departure_date, seats_offered, notes, " +
                    "created_at, updated_at) VALUES ('$posting', '$member', 'OFFER', 'A', 'B', DATE '2031-01-01', 2, 'Notiz 18:30', " +
                    "TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2026-01-01 00:00:00')",
            )
            flyway(null).migrate()

            // defaults of the existing rows: no consent, no decider, no time; the note is untouched
            scalar("SELECT translation_consent FROM carpool_posting WHERE id = '$posting'") { it.getBoolean(1) } shouldBe false
            count(
                "SELECT COUNT(*) FROM carpool_posting WHERE id = '$posting' AND translation_consent_by IS NULL " +
                    "AND translation_consent_at IS NULL AND notes = 'Notiz 18:30'",
            ) shouldBe 1
            scalar("SELECT carpool_translation_enabled FROM organization_settings") { it.getBoolean(1) } shouldBe false

            // chk_carpool_posting_translation_consent: TRUE needs the decider AND the time
            rejected("UPDATE carpool_posting SET translation_consent = TRUE WHERE id = '$posting'") shouldBe true
            rejected(
                "UPDATE carpool_posting SET translation_consent = TRUE, translation_consent_by = '$member' WHERE id = '$posting'",
            ) shouldBe
                true
            rejected(
                "UPDATE carpool_posting SET translation_consent = TRUE, translation_consent_at = TIMESTAMP '2026-11-05 10:00:00' " +
                    "WHERE id = '$posting'",
            ) shouldBe true
            rejected(
                "UPDATE carpool_posting SET translation_consent = TRUE, translation_consent_by = '$member', " +
                    "translation_consent_at = TIMESTAMP '2026-11-05 10:00:00' WHERE id = '$posting'",
            ) shouldBe false
            // fk_carpool_posting_translation_consent_by: the decider must be a member
            rejected("UPDATE carpool_posting SET translation_consent_by = '${UUID.randomUUID()}' WHERE id = '$posting'") shouldBe true

            // content_translation: CARPOOL / NOTES are allowed now, every earlier type and field stays, ARTICLE and a foreign field are not
            val sha = "a".repeat(64)
            val insertTranslation = { type: String, field: String ->
                "INSERT INTO content_translation (content_type, content_id, field, source_sha256, source_lang, target_lang, " +
                    "translated_text, model_profile, created_at) VALUES ('$type', '${UUID.randomUUID()}', '$field', '$sha', 'de', 'en', " +
                    "'x', 'm', TIMESTAMP '2026-11-05 10:00:00')"
            }
            rejected(insertTranslation("CARPOOL", "NOTES")) shouldBe false
            listOf(
                "EVENT",
                "PARTNER_EVENT",
                "AUCTION",
                "PARTNER_AUCTION",
            ).forEach { rejected(insertTranslation(it, "TITLE")) shouldBe false }
            listOf("TITLE", "SUMMARY", "DESCRIPTION", "COVER_IMAGE_ALT").forEach {
                rejected(insertTranslation("EVENT", it)) shouldBe false
            }
            rejected(insertTranslation("ARTICLE", "TITLE")) shouldBe true
            rejected(insertTranslation("CARPOOL", "BODY")) shouldBe true

            // audit_log_entry.entity_type: EVERY literal of the enum (old ones and the new one) is accepted, a foreign one is not
            fun auditInsert(entityType: String) =
                "INSERT INTO audit_log_entry (id, sequence_number, occurred_at, entity_type, entity_id, action, entry_hash) VALUES " +
                    "('${UUID.randomUUID()}', ${System.nanoTime()}, TIMESTAMP '2026-11-05 10:00:00', '$entityType', " +
                    "'${UUID.randomUUID()}', " +
                    "'UPDATE', '${"b".repeat(64)}')"
            AuditEntityType.entries.forEach { rejected(auditInsert(it.name)) shouldBe false }
            AuditEntityType.entries.map { it.name }.contains("CARPOOL_TRANSLATION_CONSENT") shouldBe true
            rejected(auditInsert("NOT_A_REAL_ENTITY")) shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
