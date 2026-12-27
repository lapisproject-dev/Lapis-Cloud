package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.browser.document
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.FiscalYearOverviewDto
import network.lapis.cloud.shared.domain.FiscalYearRowDto
import network.lapis.cloud.shared.domain.FiscalYearState
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.PostingDto
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.domain.SessionInfoDto
import network.lapis.cloud.shared.rpc.IFiscalYearCloseService
import org.w3c.dom.HTMLButtonElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.404 -- the fiscal year tab: actions follow the server's flags, reopening goes form, password, call. */
class FiscalYearScreensDomTest {
    private val stylesLoaded = loadA11yStyles()

    private fun session() =
        SessionInfoDto(
            memberId = "admin-1",
            displayName = "Ada Admin",
            role = AccountRole.ADMIN,
            status = MemberStatus.ACTIVE,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
            isAdmin = true,
            stepUpAvailable = true,
        )

    private val closed =
        FiscalYearRowDto(
            year = 2025,
            state = FiscalYearState.CLOSED,
            version = 3,
            postedCount = 4,
            confirmedByDisplayName = "<img src=x>",
            confirmedAt = LocalDateTime(2026, 2, 1, 10, 0),
            canReopen = true,
        )

    private class Calls {
        val order = mutableListOf<String>()
    }

    private suspend fun scenario(
        rows: List<FiscalYearRowDto>,
        block: suspend (HTMLElement, Calls) -> Unit,
    ) {
        val overviewRoute = routeOf { rpcService<IFiscalYearCloseService>().getFiscalYearOverview() }
        val reopenRoute = routeOf { rpcService<IFiscalYearCloseService>().reopenFiscalYear(1, "x", 1, 1) }
        val calls = Calls()
        AppState.setSession(session())
        withFetchStub(
            respond = { request ->
                when {
                    !request.isRpc -> {
                        calls.order += "step-up ${request.body}"
                        StubResponse(status = 204)
                    }
                    request.rpcRoute == overviewRoute ->
                        request.answerWith(
                            jsonOf(FiscalYearOverviewDto.serializer(), FiscalYearOverviewDto(LocalDate(2025, 12, 31), rows)),
                        )
                    request.rpcRoute == reopenRoute -> {
                        calls.order += "reopen"
                        request.answerWith(jsonOf(FiscalYearRowDto.serializer(), rows.first()))
                    }
                    else -> request.answerWith("null")
                }
            },
        ) { _ ->
            mountedForm("fiscal-years") { root, element ->
                renderFiscalYearsTab(root)
                awaitAppScopeIdle("the tab finished loading")
                block(element(), calls)
            }
        }
    }

    private fun openModals(): List<HTMLElement> {
        val modals = document.querySelectorAll(".modal.show")
        return (0 until modals.length).map { modals.item(it) as HTMLElement }
    }

    private fun HTMLElement.type(
        selector: String,
        value: String,
    ) {
        val field = querySelector(selector)
        if (field is HTMLTextAreaElement) field.value = value else (field as HTMLInputElement).value = value
        field.dispatchEvent(Event("input"))
        field.dispatchEvent(Event("change"))
    }

    @Test
    fun onlyTheFlaggedActionsAreOffered_andNamesAreText(): Promise<Unit> =
        formTest {
            scenario(listOf(closed)) { page, _ ->
                val labels = (0 until page.querySelectorAll("button").length).map { page.querySelectorAll("button").item(it)!!.textContent }
                assertTrue(labels.any { it?.trim() == "Wiedereröffnen" })
                assertFalse(labels.any { it?.trim() == "Abschluss beantragen" || it?.trim() == "Abschluss bestätigen" })
                assertNull(page.querySelector("img"))
            }
        }

    @Test
    fun reopening_asksForReasonAndYear_thenThePassword_thenCalls(): Promise<Unit> =
        formTest {
            scenario(listOf(closed)) { page, calls ->
                page.buttonNamed("Wiedereröffnen").click()
                awaitUntil("form") { openModals().isNotEmpty() }
                val form = openModals().last()
                val confirm = form.buttonNamed("Wiedereröffnen") as HTMLButtonElement
                assertTrue(confirm.disabled, "locked until the year is typed")
                form.type("textarea", "zu kurz")
                form.type("input", "2024")
                assertTrue(confirm.disabled)
                form.type("input", "2025")
                awaitUntil("unlocked") { !confirm.disabled }
                confirm.click()
                awaitUntil("field error") { form.querySelector("[aria-invalid=true]") != null }
                assertTrue(calls.order.isEmpty())
                form.type("textarea", "Nachbuchung erforderlich")
                confirm.click()
                awaitUntil("password") { openModals().any { it.querySelector("input[type=password]") != null } }
                assertTrue(calls.order.isEmpty(), "nothing is called before the password")
                val stepUp = openModals().first { it.querySelector("input[type=password]") != null }
                stepUp.type("input[type=password]", "a-test-password")
                stepUp.buttonNamed("Bestätigen").click()
                awaitUntil("reopened") { calls.order.size == 2 }
                assertTrue(calls.order[0].contains("FISCAL_YEAR_REOPEN") && calls.order[0].contains("2025"))
                assertEquals("reopen", calls.order[1])
            }
        }

    @Test
    fun aBoardMemberGetsNoFiscalTab_evenByDeepLink_andNothingIsAsked(): Promise<Unit> =
        formTest {
            val overviewRoute = routeOf { rpcService<IFiscalYearCloseService>().getFiscalYearOverview() }
            var asked = 0
            AppState.setSession(session().copy(role = AccountRole.BOARD, isAdmin = false))
            withFetchStub(
                respond = { request ->
                    if (request.isRpc && request.rpcRoute == overviewRoute) asked++
                    if (request.isRpc) request.answerWith("null") else StubResponse(status = 204)
                },
            ) { _ ->
                mountedForm("ledger-board") { root, element ->
                    renderLedgerScreen(root, "#/ledger?tab=geschaeftsjahre")
                    awaitAppScopeIdle("the screen finished loading")
                    assertNotNull(element().querySelector("#ledger-tab-journal"))
                    assertNull(element().querySelector("#ledger-tab-fiscal"))
                    assertEquals(0, asked)
                }
            }
        }

    private fun entry(
        reversible: Boolean,
        reason: String?,
        reversedBy: String? = null,
    ) = JournalEntryDto(
        id = "e-1",
        entryDate = LocalDate(2026, 3, 1),
        description = "Buchung",
        voucherReference = null,
        createdBy = "m-1",
        createdByDisplayName = "Ada",
        status = JournalEntryStatus.POSTED,
        postedAt = LocalDateTime(2026, 3, 1, 10, 0),
        createdAt = LocalDateTime(2026, 3, 1, 10, 0),
        postings = emptyList(),
        reversible = reversible,
        notReversibleReason = reason,
        reversedByEntryId = reversedBy,
    )

    @Test
    fun reversalSection_showsTheButtonOnlyWhenBookableAndReversible_elseTheReason(): Promise<Unit> =
        formTest {
            suspend fun shown(
                value: JournalEntryDto,
                canBook: Boolean,
                block: (HTMLElement) -> Unit,
            ) {
                mountedForm("reversal-section") { root, element ->
                    renderReversalSection(root, value, canBook) {}
                    awaitAppScopeIdle("rendered")
                    block(element())
                }
            }
            shown(entry(reversible = true, reason = null), canBook = true) { assertNotNull(it.querySelector("button")) }
            shown(entry(reversible = true, reason = null), canBook = false) { assertNull(it.querySelector("button")) }
            shown(entry(reversible = false, reason = "CERTIFIED"), canBook = true) {
                assertNull(it.querySelector("button"))
                assertTrue(it.textContent.orEmpty().contains("bereits bescheinigt"))
            }
            shown(entry(reversible = false, reason = "ALREADY_REVERSED", reversedBy = "e-2"), canBook = true) {
                assertTrue(
                    it
                        .querySelector("a")
                        ?.getAttribute("href")
                        .orEmpty()
                        .endsWith("/ledger/journal/e-2"),
                )
            }
        }

    @Test
    fun reversalDangerNote_warnsAboutAPossibleEarlierReceipt() {
        val donation = entry(reversible = true, reason = null).copy(donorMemberId = "m-2")
        assertNull(reversalDangerNote(entry(reversible = true, reason = null)))
        assertFalse(reversalDangerNote(donation).orEmpty().contains("Dokumentenarchiv"))
        assertTrue(reversalDangerNote(donation.copy(possibleEarlierReceipt = true)).orEmpty().contains("Dokumentenarchiv"))
    }

    @Test
    fun tabRoute_dateBounds_andRefusalTexts() {
        assertEquals(LedgerTab.FISCAL_YEARS, parseLedgerTab("#/ledger?tab=geschaeftsjahre"))
        assertEquals("/ledger?tab=geschaeftsjahre", ledgerListRoute(LedgerTab.FISCAL_YEARS))
        assertEquals("/ledger/fiscal-years/2025", fiscalYearRoute(2025))
        val today = LocalDate(2026, 12, 27)
        assertEquals(
            LocalDate(2026, 1, 1) to today,
            reversalDateBounds(LocalDate(2025, 3, 1), donation = false, lockedThrough = LocalDate(2025, 12, 31), today = today),
        )
        assertEquals(
            LocalDate(2025, 3, 1) to LocalDate(2025, 12, 31),
            reversalDateBounds(LocalDate(2025, 3, 1), donation = true, lockedThrough = null, today = today),
        )
        val reasons =
            listOf("IS_REVERSAL", "ALREADY_REVERSED", "SOURCE_OWNED", "CHAPTER_DONATION", "CERTIFIED", "DONATION_YEAR_CLOSED")
        assertEquals(reasons.size, reasons.map { assertNotNull(reversalRefusalText(it)) }.toSet().size)
        assertNull(reversalRefusalText("DRAFT"))
        assertNull(journalStateText(null, null))
        val debit =
            PostingDto(
                id = "p",
                ledgerAccountId = "a",
                ledgerAccountNumber = "1",
                ledgerAccountName = "A",
                side = PostingSide.DEBIT,
                amount = 1.0.toDecimal(),
                sphere = GemeinnuetzigkeitSphere.IDEELLER_BEREICH,
                vatAmount = 0.0.toDecimal(),
            )
        assertEquals(PostingSide.CREDIT, mirroredPostings(listOf(debit)).single().side)
    }
}
