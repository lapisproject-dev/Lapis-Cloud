package network.lapis.cloud.server.db

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import network.lapis.cloud.server.testdb.PostgresConfigured
import java.util.UUID

/** V1.9.399 -- V201 (`posting.amount > 0`) on a database that already holds a zero row, and on an empty one. */
abstract class PostingAmountConstraintMigrationScenarios(
    private val newHarness: () -> MigrationHarness,
    private val postgres: Boolean,
) : FunSpec({
        fun MigrationHarness.exec(sql: String) = connection { c -> c.createStatement().use { it.execute(sql) } }

        fun MigrationHarness.single(sql: String): String? =
            connection { c ->
                c.createStatement().use { st ->
                    st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null }
                }
            }

        fun MigrationHarness.insertZeroPosting(amount: String): Result<Boolean> {
            val entry = UUID.randomUUID()
            val account = UUID.randomUUID()
            val member = UUID.randomUUID()
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES ('$member', 'm', '$member@example.org', " +
                    "'ACTIVE', DATE '2020-01-01')",
            )
            exec(
                "INSERT INTO ledger_account (id, account_number, name, account_class, type, active) VALUES " +
                    "('$account', '${(1..99999).random()}', 'a', 0, 'ASSET', TRUE)",
            )
            exec(
                "INSERT INTO journal_entry (id, entry_date, description, created_by, status, created_at) VALUES " +
                    "('$entry', DATE '2025-01-01', 'd', '$member', 'DRAFT', TIMESTAMP '2025-01-01 00:00:00')",
            )
            return runCatching {
                exec(
                    "INSERT INTO posting (id, journal_entry_id, ledger_account_id, side, amount, sphere) VALUES " +
                        "('${UUID.randomUUID()}', '$entry', '$account', 'DEBIT', $amount, 'IDEELLER_BEREICH')",
                )
            }
        }

        test("an old zero row stays unchanged, the migration succeeds and new zero rows are refused on PostgreSQL") {
            val h = newHarness()
            try {
                h.flyway("200").migrate()
                h.insertZeroPosting("0").isSuccess shouldBe true
                h.flyway("201").migrate()
                h.single("SELECT COUNT(*) FROM posting WHERE amount = 0") shouldBe "1"
                if (postgres) {
                    h.insertZeroPosting("0").exceptionOrNull() shouldNotBe null
                    h.single("SELECT convalidated FROM pg_constraint WHERE conname = 'chk_posting_amount_positive'") shouldBe "f"
                }
            } finally {
                h.close()
            }
        }

        test("on a clean database the rule is complete") {
            val h = newHarness()
            try {
                h.flyway(null).migrate()
                h.insertZeroPosting("0").exceptionOrNull() shouldNotBe null
                h.insertZeroPosting("1").isSuccess shouldBe true
                if (postgres) {
                    h.single("SELECT convalidated FROM pg_constraint WHERE conname = 'chk_posting_amount_positive'") shouldBe "t"
                }
            } finally {
                h.close()
            }
        }
    })

class PostingAmountConstraintMigrationH2Test : PostingAmountConstraintMigrationScenarios({ H2MigrationHarness() }, postgres = false)

@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class PostingAmountConstraintMigrationPostgresTest :
    PostingAmountConstraintMigrationScenarios({ PostgresMigrationHarness() }, postgres = true)
