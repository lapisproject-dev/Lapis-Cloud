package network.lapis.cloud.server.partner

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * V1.9.345 (T4) -- `V179__partner_event_translation.sql` on the real upgrade path V178 -> V179, on H2 and on PostgreSQL: old rows get the safe defaults
 * (a cached event is not translatable until the next fetch), the ETags are reset, the CHECKs bite, a re-run is a no-op and V178 stays untouched.
 *
 * On PostgreSQL the upgrade runs in a scratch schema of the spec's own database, so the template database stays migrated.
 */
abstract class PartnerTranslationMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:t4-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "t4mig"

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

        test("V178 -> V179: defaults are safe, ETags are reset, the CHECKs bite, a re-run is a no-op") {
            flyway("178").migrate()
            val a = UUID.randomUUID()
            val d = UUID.randomUUID()
            exec(
                "INSERT INTO partner_server (id, host, active, created_at, last_status, event_count, " +
                    "consecutive_failures, next_fetch_at, etag) " +
                    "VALUES ('$a', 'a.beispiel.de', TRUE, TIMESTAMP '2026-11-01 10:00:00', 'OK', 1, 0, TIMESTAMP '2026-11-05 11:00:00', 'W/\"abc\"')",
            )
            exec(
                "INSERT INTO partner_discovered_server (id, host, root_partner_server_id, hops, created_at, next_fetch_at, etag) " +
                    "VALUES ('$d', 'd.beispiel.de', '$a', 2, TIMESTAMP '2026-11-05 10:00:00', TIMESTAMP '2026-11-05 11:00:00', 'W/\"xyz\"')",
            )
            val event = UUID.randomUUID()
            exec(
                "INSERT INTO partner_event (id, partner_server_id, remote_server_id, remote_event_id, title, " +
                    "starts_at, ends_at, time_zone, online, " +
                    "url, fetched_at, expires_at, origin_host) VALUES ('$event', '$a', '${UUID.randomUUID()}', 'e1', 'T', " +
                    "TIMESTAMP '2026-11-12 18:00:00', TIMESTAMP '2026-11-12 20:00:00', 'UTC', FALSE, 'https://a.beispiel.de/e', " +
                    "TIMESTAMP '2026-11-05 10:00:00', TIMESTAMP '2026-11-05 16:00:00', 'a.beispiel.de')",
            )
            flyway(null).migrate()

            // the operator switch defaults to ON (a refusal is the operator's act), the cached event to NOT translatable
            scalar("SELECT translation_allowed FROM partner_server WHERE id = '$a'") { it.getBoolean(1) } shouldBe true
            scalar("SELECT translation_consent FROM partner_event WHERE id = '$event'") { it.getBoolean(1) } shouldBe false
            count("SELECT COUNT(*) FROM partner_event WHERE id = '$event' AND source_lang IS NULL AND translation_key IS NULL") shouldBe 1
            // the next fetch must be unconditional, or a 304 would keep the consent FALSE forever
            count("SELECT COUNT(*) FROM partner_server WHERE etag IS NOT NULL") shouldBe 0
            count("SELECT COUNT(*) FROM partner_discovered_server WHERE etag IS NOT NULL") shouldBe 0

            // source_lang: the supported codes only
            rejected("UPDATE partner_event SET source_lang = 'pt' WHERE id = '$event'") shouldBe true
            rejected("UPDATE partner_event SET source_lang = 'DE' WHERE id = '$event'") shouldBe true
            rejected("UPDATE partner_event SET source_lang = 'de' WHERE id = '$event'") shouldBe false
            // content_translation: PARTNER_EVENT is allowed now, anything else still is not
            val insertTranslation = { type: String ->
                "INSERT INTO content_translation (content_type, content_id, field, source_sha256, source_lang, " +
                    "target_lang, translated_text, " +
                    "model_profile, created_at) VALUES ('$type', '${UUID.randomUUID()}', 'TITLE', '${"a".repeat(
                        64,
                    )}', 'de', 'en', 'x', 'm', " +
                    "TIMESTAMP '2026-11-05 10:00:00')"
            }
            rejected(insertTranslation("PARTNER_EVENT")) shouldBe false
            rejected(insertTranslation("EVENT")) shouldBe false
            rejected(insertTranslation("XYZ")) shouldBe true
            rejected(insertTranslation("ARTICLE")) shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
