package network.lapis.cloud.server.accounting.audit

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.CashAuditRules
import network.lapis.cloud.shared.rpc.ICashAuditService
import java.io.File

private val mainRoot = File("src/main/kotlin/network/lapis/cloud/server")

private fun sources(): Map<String, String> =
    mainRoot
        .walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .associate { it.relativeTo(mainRoot).path to it.readText() }

private fun filesContaining(pattern: Regex): List<String> = sources().filterValues { pattern.containsMatchIn(it) }.keys.toList()

private fun writes(table: String) = Regex("""\b$table\s*\.\s*(insert|update|deleteWhere|upsert|batchInsert)\b""")

/** V1.9.400 -- the structure behind "the auditor can only read": single writers, one gate, one auditor write method. */
class CashAuditTripwireTest :
    FunSpec({
        test("the scan sees the sources") {
            (sources().size > 100) shouldBe true
        }

        test("every table has exactly one writer") {
            filesContaining(writes("CashAuditGrantTable")) shouldContainExactlyInAnyOrder listOf("accounting/audit/CashAuditGrantStore.kt")
            filesContaining(writes("DonationReceiptRegisterTable")) shouldContainExactlyInAnyOrder
                listOf("accounting/receipts/DonationReceiptRegister.kt")
            filesContaining(Regex("""it\[collectiveReceiptsEnabled]""")) shouldContainExactlyInAnyOrder
                listOf("accounting/receipts/CollectiveReceiptSwitch.kt")
        }

        test("the grant gate is used by the auditor service and the CSV export only") {
            filesContaining(Regex("""requireActiveCashAuditGrant\(""")) shouldContainExactlyInAnyOrder
                listOf("accounting/audit/CashAuditAccess.kt", "rpc/CashAuditService.kt", "routes/DonationReceiptRoutes.kt")
        }

        test("no API key, MCP or public API path reaches the cash audit") {
            sources()
                .filterKeys { it.startsWith("mcp/") || it.startsWith("api/") || it.contains("PublicApi") || it.contains("McpRoutes") }
                .filterValues { "CashAudit" in it }
                .keys
                .toList()
                .shouldBeEmpty()
        }

        test("the auditor service writes only through the store") {
            val service = sources().getValue("rpc/CashAuditService.kt")
            Regex("""\.(insert|update|deleteWhere|upsert)\s*[({]""").findAll(service).count() shouldBe 0
        }

        test("the auditor screen calls no service but the cash audit one") {
            val screen =
                File("../lapis-client/src/jsMain/kotlin/network/lapis/cloud/client/CashAuditScreen.kt").readText()
            Regex("""rpcService<(\w+)>""").findAll(screen).map { it.groupValues[1] }.toSet() shouldContainExactlyInAnyOrder
                setOf("ICashAuditService")
        }

        test("the suggested end date is 31 March of the next year, at least eight weeks, at most twelve months") {
            CashAuditRules.suggestedValidUntil(fiscalYear = 2025, today = LocalDate(2026, 1, 10)) shouldBe LocalDate(2026, 3, 31)
            CashAuditRules.suggestedValidUntil(fiscalYear = 2025, today = LocalDate(2026, 3, 1)) shouldBe LocalDate(2026, 4, 26)
            CashAuditRules.suggestedValidUntil(fiscalYear = 2027, today = LocalDate(2026, 3, 1)) shouldBe LocalDate(2027, 3, 1)
        }

        test("the service has exactly one method an auditor writes with") {
            ICashAuditService::class.java.declaredMethods
                .map { it.name }
                .distinct() shouldContainExactlyInAnyOrder
                listOf(
                    "listCashAuditGrants",
                    "grantCashAudit",
                    "revokeCashAudit",
                    "suggestCashAuditValidUntil",
                    "listMyCashAuditGrants",
                    "auditJournalPage",
                    "auditJournalEntry",
                    "auditAccounts",
                    "auditCostCenters",
                    "auditBankLines",
                    "auditOpenItems",
                    "auditLog",
                    "verifyCashAuditChainWindow",
                    "submitCashAuditSignOff",
                )
        }
    })
