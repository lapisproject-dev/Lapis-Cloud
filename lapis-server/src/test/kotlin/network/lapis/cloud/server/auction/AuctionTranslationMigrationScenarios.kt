package network.lapis.cloud.server.auction

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * V1.9.346 (T5) -- `V180__auction_translation.sql` on the real upgrade path V179 -> V180, on H2 and on PostgreSQL: old rows get the safe defaults
 * (no consent, no source language), the auction pull ETag is reset, the CHECKs bite and a re-run is a no-op.
 *
 * On PostgreSQL the upgrade runs in a scratch schema of the spec's own database, so the template database stays migrated.
 */
abstract class AuctionTranslationMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:t5-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "t5mig"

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

        test("V179 -> V180: defaults are safe, the ETag is reset, the CHECKs and the FK bite, a re-run is a no-op") {
            flyway("179").migrate()
            val member = UUID.randomUUID()
            val partner = UUID.randomUUID()
            val auction = UUID.randomUUID()
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'T5', 't5-mig-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            exec(
                "INSERT INTO partner_server (id, host, created_at, next_fetch_at, auction_pull_etag) VALUES ('$partner', 'a.example', " +
                    "TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2026-01-01 00:00:00', 'W/\"auc\"')",
            )
            exec(
                "INSERT INTO auction (id, title, description, starting_bid_ltr, status, seller_member_id, listing_fee_ltr, " +
                    "created_at, ends_at) VALUES ('$auction', 'alt', 'd', 5.00, 'OPEN', '$member', 0.01, " +
                    "TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2027-01-01 00:00:00')",
            )

            fun hint(teaser: String) =
                "INSERT INTO auction_received_hint (id, teaser_id, origin_host, hops, max_hops, source_partner_id, revision, title, " +
                    "currency, price_kind, price_minor, buy_now_minor, offers_possible, ends_at, price_as_of, origin_signature, " +
                    "received_at, last_seen_at, expires_at) VALUES ('${UUID.randomUUID()}', '${teaser.repeat(64)}', 'b.example', 1, 1, " +
                    "'$partner', 1, 't', 'EUR', 'START', 1000, NULL, FALSE, TIMESTAMP '2030-01-02 00:00:00', " +
                    "TIMESTAMP '2030-01-01 00:00:00', 'sig', TIMESTAMP '2030-01-01 00:00:00', TIMESTAMP '2030-01-01 00:00:00', " +
                    "TIMESTAMP '2030-01-02 00:00:00')"
            exec(hint("a"))
            flyway(null).migrate()

            // defaults of the existing rows
            scalar("SELECT translation_consent FROM auction WHERE id = '$auction'") { it.getBoolean(1) } shouldBe false
            val untouched =
                "SELECT COUNT(*) FROM auction WHERE id = '$auction' AND translation_consent_by IS NULL AND translation_consent_at IS NULL"
            count(untouched) shouldBe 1
            scalar("SELECT translation_consent FROM auction_received_hint") { it.getBoolean(1) } shouldBe false
            count("SELECT COUNT(*) FROM auction_received_hint WHERE source_lang IS NULL AND translation_key IS NULL") shouldBe 1
            scalar("SELECT auction_translation_enabled FROM organization_settings") { it.getBoolean(1) } shouldBe false
            // the pull ETag is reset, or a 304 would keep the consent FALSE forever
            count("SELECT COUNT(*) FROM partner_server WHERE auction_pull_etag IS NOT NULL") shouldBe 0

            // chk_auction_translation_consent: TRUE needs the decider AND the time
            rejected("UPDATE auction SET translation_consent = TRUE WHERE id = '$auction'") shouldBe true
            rejected("UPDATE auction SET translation_consent = TRUE, translation_consent_by = '$member' WHERE id = '$auction'") shouldBe
                true
            rejected(
                "UPDATE auction SET translation_consent = TRUE, translation_consent_at = TIMESTAMP '2026-11-05 10:00:00' WHERE id = '$auction'",
            ) shouldBe true
            rejected(
                "UPDATE auction SET translation_consent = TRUE, translation_consent_by = '$member', " +
                    "translation_consent_at = TIMESTAMP '2026-11-05 10:00:00' WHERE id = '$auction'",
            ) shouldBe false
            // fk_auction_translation_consent_by: the decider must be a member
            rejected("UPDATE auction SET translation_consent_by = '${UUID.randomUUID()}' WHERE id = '$auction'") shouldBe true

            // chk_auction_received_hint_source_lang: the supported codes only
            rejected("UPDATE auction_received_hint SET source_lang = 'xx'") shouldBe true
            rejected("UPDATE auction_received_hint SET source_lang = 'DE'") shouldBe true
            rejected("UPDATE auction_received_hint SET source_lang = 'de'") shouldBe false

            // chk_content_translation_type: AUCTION and PARTNER_AUCTION are allowed now, ARTICLE is not
            val sha = "a".repeat(64)
            val insertTranslation = { type: String ->
                "INSERT INTO content_translation (content_type, content_id, field, source_sha256, source_lang, target_lang, " +
                    "translated_text, model_profile, created_at) VALUES ('$type', '${UUID.randomUUID()}', 'TITLE', '$sha', 'de', 'en', " +
                    "'x', 'm', TIMESTAMP '2026-11-05 10:00:00')"
            }
            rejected(insertTranslation("AUCTION")) shouldBe false
            rejected(insertTranslation("PARTNER_AUCTION")) shouldBe false
            rejected(insertTranslation("EVENT")) shouldBe false
            rejected(insertTranslation("ARTICLE")) shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
