package network.lapis.cloud.server.db

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import network.lapis.cloud.server.testdb.PostgresConfigured
import java.util.UUID

/**
 * V1.9.351 -- `V182__partner_auction_translation.sql` on the upgrade path V181 -> V182, on H2 AND on PostgreSQL: an existing auction gets text
 * version 1, the CHECK refuses 0, the auction pull ETags are reset, a re-run is a no-op.
 */
abstract class PartnerAuctionTranslationMigrationScenarios(
    private val newHarness: () -> MigrationHarness,
) : FunSpec({
        lateinit var h: MigrationHarness

        fun exec(sql: String) = h.connection { c -> c.createStatement().use { it.execute(sql) } }

        fun scalar(sql: String): String? =
            h.connection { c ->
                c.createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }
            }

        val member = UUID.randomUUID().toString()
        val auction = UUID.randomUUID().toString()
        val partner = UUID.randomUUID().toString()

        beforeSpec {
            h = newHarness()
            h.flyway("181").migrate()
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'T5c', 't5c-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            exec(
                "INSERT INTO auction (id, title, description, status, seller_member_id, listing_fee_ltr, created_at, ends_at, currency, " +
                    "starting_price_minor, seller_disclaimer_version) VALUES ('$auction', 'T', 'd', 'OPEN', '$member', 0, " +
                    "TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2030-01-01 00:00:00', 'EUR', 1000, 'test')",
            )
            exec(
                "INSERT INTO partner_server (id, host, created_at, next_fetch_at, auction_pull_etag) VALUES ('$partner', 'a.example', " +
                    "TIMESTAMP '2026-01-01 00:00:00', TIMESTAMP '2026-01-01 00:00:00', '\"etag\"')",
            )
            h.flyway(null).migrate()
        }
        afterSpec { h.close() }

        test("an existing auction keeps text version 1 and the CHECK refuses anything below 1") {
            scalar("SELECT translation_consent_text_version FROM auction WHERE id = '$auction'") shouldBe "1"
            val failure =
                runCatching { exec("UPDATE auction SET translation_consent_text_version = 0 WHERE id = '$auction'") }.exceptionOrNull()
            generateSequence(failure) { it.cause }.joinToString(" ") { it.message.orEmpty() }.lowercase() shouldContain
                "chk_auction_translation_consent_text_version"
            exec("UPDATE auction SET translation_consent_text_version = 2 WHERE id = '$auction'")
        }

        test("the auction pull ETags are reset") {
            scalar("SELECT auction_pull_etag FROM partner_server WHERE id = '$partner'") shouldBe null
        }

        test("a re-run is a no-op") {
            h.flyway(null).migrate().migrationsExecuted shouldBe 0
        }
    })

class PartnerAuctionTranslationMigrationTest : PartnerAuctionTranslationMigrationScenarios({ H2MigrationHarness() })

@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PartnerAuctionTranslationMigrationPostgresTest : PartnerAuctionTranslationMigrationScenarios({ PostgresMigrationHarness() })
