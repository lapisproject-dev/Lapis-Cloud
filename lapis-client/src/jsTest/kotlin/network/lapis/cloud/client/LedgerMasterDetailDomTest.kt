package network.lapis.cloud.client

import io.kvision.panel.SimplePanel
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryPageDto
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.JournalPageQuery
import network.lapis.cloud.shared.domain.LedgerAccountDto
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.rpc.IAccountingService
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals

class LedgerMasterDetailDomTest {
    private val account = LedgerAccountDto("a/b?c", "1200", "Bank", 1, LedgerAccountType.entries.first(), true)
    private val entry =
        JournalEntryDto(
            id = "e/1?x",
            entryDate = LocalDate(2026, 5, 1),
            description = "Miete",
            voucherReference = null,
            createdBy = "m",
            createdByDisplayName = "Kasse",
            status = JournalEntryStatus.DRAFT,
            postedAt = null,
            createdAt = LocalDateTime(2026, 5, 1, 10, 0),
            postings = emptyList(),
        )

    private fun respondWith(
        accounts: String,
        journal: String,
    ): (RecordedRequest) -> StubResponse =
        { req ->
            when {
                !req.isRpc -> StubResponse()
                req.rpcRoute == accounts ->
                    req.answerWith(jsonOf(ListSerializer(LedgerAccountDto.serializer()), listOf(account)))
                req.rpcRoute == journal ->
                    req.answerWith(jsonOf(JournalEntryPageDto.serializer(), JournalEntryPageDto(listOf(entry), 1L)))
                else -> req.answerWith("[]")
            }
        }

    private fun list(
        base: String,
        id: String,
        label: String,
        render: (SimplePanel) -> Unit,
    ): Promise<Unit> =
        formTest {
            signIn(AccountRole.BOARD)
            val accounts = routeOf { rpcService<IAccountingService>().listLedgerAccounts(true) }
            val journal = routeOf { rpcService<IAccountingService>().listJournalPage(JournalPageQuery()) }
            withFetchStub(respond = respondWith(accounts, journal)) { _ ->
                mountedForm("ledger-md") { root, element ->
                    render(root)
                    awaitUntil("the link") { element().recordLinks().isNotEmpty() }
                    element().assertRecordList(base, id, label)
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun accounts_areLinked(): Promise<Unit> =
        list(LEDGER_ACCOUNTS_BASE, account.id, "Konten") { renderLedgerAccountsTab(it, false, SimplePanel()) }

    @Test
    fun journal_isLinked(): Promise<Unit> =
        list(LEDGER_JOURNAL_BASE, entry.id, "Journal") { renderLedgerJournalTab(it, false, SimplePanel()) }

    private fun journalDetail(role: AccountRole): Promise<Unit> =
        formTest {
            signIn(role)
            withFetchStub(
                respond = { req ->
                    if (req.isRpc) req.answerWith(jsonOf(JournalEntryDto.serializer(), entry)) else StubResponse()
                },
            ) { _ ->
                mountedForm("ledger-md-entry") { root, element ->
                    renderLedgerJournalDetailScreen(root, entry.id)
                    awaitUntil("the title") { element().querySelector("h1")?.textContent == "Miete" }
                    element().buttonNamed("Zur Übersicht")
                    val book = element().allOf("button").count { it.textContent.orEmpty().trim() == "Buchen" }
                    assertEquals(if (role == AccountRole.BOARD) 0 else 1, book)
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun journalDetail_treasurer_canBook(): Promise<Unit> = journalDetail(AccountRole.TREASURER)

    @Test
    fun journalDetail_board_cannotBook(): Promise<Unit> = journalDetail(AccountRole.BOARD)

    @Test
    fun accountDetail_unknownId_isOneSentence(): Promise<Unit> =
        formTest {
            signIn(AccountRole.BOARD)
            withFetchStub(respond = { req -> if (req.isRpc) req.answerWith("[]") else StubResponse() }) { _ ->
                mountedForm("ledger-md-unknown") { root, element ->
                    renderLedgerAccountDetailScreen(root, "gone")
                    element().assertNotFoundPage("Eintrag nicht gefunden.")
                }
            }
            AppState.setSession(null)
        }

    @Test
    fun theListRoute_carriesOnlyStructuralFilters() {
        MasterDetailFocus.clearAll()
        writeLedgerFilters(LedgerTab.JOURNAL, mapOf("status" to "DRAFT", "from" to "2026-01-01", "q" to "Erika Muster"))
        assertEquals("/ledger?tab=journal&status=DRAFT&from=2026-01-01", ledgerListRoute(LedgerTab.JOURNAL))
        assertEquals("/ledger?tab=konten", ledgerListRoute(LedgerTab.ACCOUNTS))
        MasterDetailFocus.clearAll()
        kotlinx.browser.window.history
            .replaceState(null, "", "#")
    }
}
