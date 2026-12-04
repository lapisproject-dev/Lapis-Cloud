package network.lapis.cloud.client

import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.BankCsvDialect
import network.lapis.cloud.shared.domain.BankStatementFormat
import network.lapis.cloud.shared.domain.BankStatementImportDto
import network.lapis.cloud.shared.domain.BankStatementImportPageDto
import network.lapis.cloud.shared.domain.BankStatementLineDto
import network.lapis.cloud.shared.domain.BankStatementLinePageDto
import network.lapis.cloud.shared.domain.BankStatementLineQuery
import network.lapis.cloud.shared.domain.BankStatementLineStatus
import network.lapis.cloud.shared.rpc.IBankStatementService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** V1.9.355: bank statements as imports -> lines -> one line. */
class BankImportMasterDetailDomTest {
    private val import =
        BankStatementImportDto(
            id = "imp-1",
            format = BankStatementFormat.MT940,
            dialect = BankCsvDialect.SPARKASSE_CAMT,
            fileName = "auszug.sta",
            accountIbanMasked = "DE...4711",
            statementFrom = null,
            statementTo = null,
            lineCount = 2,
            duplicateCount = 0,
            autoPostedCount = 0,
            uploadedByDisplayName = "Test",
            uploadedAt = LocalDateTime(2026, 3, 1, 10, 0),
        )
    private val lines = listOf(bankLine("l-1", BankStatementLineStatus.UNMATCHED), bankLine("l-2", BankStatementLineStatus.SUGGESTED))

    private fun run(
        role: AccountRole,
        block: suspend (io.kvision.panel.Root, () -> HTMLElement) -> Unit,
    ): Promise<Unit> =
        formTest {
            signIn(role)
            val importsRoute = routeOf { rpcService<IBankStatementService>().listImports() }
            val linesRoute = routeOf { rpcService<IBankStatementService>().listLines(BankStatementLineQuery()) }
            withFetchStub(
                respond = { req ->
                    when {
                        !req.isRpc -> StubResponse()
                        req.rpcRoute == importsRoute ->
                            req.answerWith(
                                jsonOf(BankStatementImportPageDto.serializer(), BankStatementImportPageDto(listOf(import), 1, 20, 0)),
                            )
                        req.rpcRoute == linesRoute ->
                            req.answerWith(
                                jsonOf(BankStatementLinePageDto.serializer(), BankStatementLinePageDto(lines, lines.size, 200, 0)),
                            )
                        else -> req.answerWith(jsonOf(ListSerializer(BankStatementLineDto.serializer()), emptyList()))
                    }
                },
            ) { _ ->
                mountedForm("bank-md") { root, element -> block(root, element) }
            }
            AppState.setSession(null)
        }

    @Test
    fun imports_areALinkedTable(): Promise<Unit> =
        run(AccountRole.TREASURER) { root, element ->
            renderBankStatementImportScreen(root)
            awaitUntil("the link") { element().recordLinks().isNotEmpty() }
            element().assertRecordList(Routes.BANK_IMPORT, "imp-1", "Kontoauszug-Importe")
        }

    @Test
    fun lines_areALinkedTable_withoutAnActionColumn(): Promise<Unit> =
        run(AccountRole.TREASURER) { root, element ->
            renderBankImportDetailScreen(root, "imp-1")
            awaitUntil("the links") { element().recordLinks().size == 2 }
            element().assertRecordList("${detailRoute(Routes.BANK_IMPORT, "imp-1")}/lines", "l-1", "Zeilen des Kontoauszugs")
            assertTrue(element().allOf("button").none { it.textContent.orEmpty().trim() == "Bearbeiten" })
            element().buttonNamed("Zur Übersicht")
        }

    @Test
    fun linePage_offersTheWorkbenchAndTheNextOpenLine_andAsksBeforeDiscarding(): Promise<Unit> =
        run(AccountRole.TREASURER) { root, element ->
            renderBankImportLineScreen(root, "imp-1", "l-1")
            awaitUntil("the page") { element().allOf("button").any { it.textContent?.trim() == "Nächste offene Zeile" } }
            element().buttonNamed("Zur Importübersicht")
            element().buttonNamed("Zeile ignorieren")
            element().typeInto("Notiz", "x")
            delay(50)
            element().buttonNamed("Nächste offene Zeile").click()
            awaitUntil("the discard dialog") { kotlinx.browser.document.querySelector(".modal.show") != null }
            lastOpenModal().buttonNamed("Verwerfen")
        }

    @Test
    fun linePage_forBoard_hasNoWorkbench(): Promise<Unit> =
        run(AccountRole.BOARD) { root, element ->
            renderBankImportLineScreen(root, "imp-1", "l-2")
            awaitUntil("the page") { element().querySelector("h1") != null }
            assertEquals(0, element().allOf("button").count { it.textContent?.trim() == "Zeile ignorieren" })
        }

    @Test
    fun linePage_ofAForeignLine_isNotFound(): Promise<Unit> =
        run(AccountRole.TREASURER) { root, element ->
            renderBankImportLineScreen(root, "imp-1", "nope")
            awaitUntil("not found") { element().textContent.orEmpty().contains("Eintrag nicht gefunden.") }
        }
}
