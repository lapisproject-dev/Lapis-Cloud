package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import io.kvision.form.check.checkBox
import kotlinx.browser.window
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryDto
import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.LedgerAccountDto
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.PostingDto
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.rpc.IAccountingService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V0.63.1: the voucher number on cash accounts, and checkboxes in inline rows. */
class LedgerV0631DomTest {
    private val cash =
        LedgerAccountDto(
            id = "a1",
            accountNumber = "1000",
            name = "Barkasse",
            accountClass = 1,
            type = LedgerAccountType.ASSET,
            active = true,
            isCashRegister = true,
        )
    private val income =
        LedgerAccountDto(
            id = "a2",
            accountNumber = "4200",
            name = "Spenden",
            accountClass = 4,
            type = LedgerAccountType.INCOME,
            active = true,
        )
    private val accounts = listOf(cash, income)

    private fun draft(voucher: String?) =
        JournalEntryDto(
            id = "j1",
            entryDate = LocalDate(2026, 1, 1),
            description = "Barspende",
            voucherReference = voucher,
            createdBy = "m1",
            createdByDisplayName = "Kasse",
            status = JournalEntryStatus.DRAFT,
            postedAt = null,
            createdAt = LocalDateTime(2026, 1, 1, 10, 0),
            postings =
                listOf(
                    posting(id = "p1", account = cash, side = PostingSide.DEBIT),
                    posting(id = "p2", account = income, side = PostingSide.CREDIT),
                ),
        )

    private fun posting(
        id: String,
        account: LedgerAccountDto,
        side: PostingSide,
    ) = PostingDto(
        id = id,
        ledgerAccountId = account.id,
        ledgerAccountNumber = account.accountNumber,
        ledgerAccountName = account.name,
        side = side,
        amount = 5.0.toDecimal(),
        sphere = GemeinnuetzigkeitSphere.IDEELLER_BEREICH,
        vatAmount = 0.0.toDecimal(),
    )

    private fun HTMLElement.fillBooking() {
        typeInto("Beschreibung", "Barspende")
        for (line in 0..1) {
            chooseIn("Konto", if (line == 0) "a1" else "a2", line)
            typeInto("Betrag", "5,00", line)
            chooseIn("Sphäre", "IDEELLER_BEREICH", line)
        }
    }

    @Test
    fun voucherProblem_onlyForACashAccountWithoutAVoucherNumber() {
        val both = listOf("a1", "a2")
        val problem = assertNotNull(journalVoucherProblem(voucherReference = " ", postingAccountIds = both, accounts = accounts))
        assertTrue(problem.contains("Belegnummer") && problem.contains("Barkasse"), problem)
        assertNull(journalVoucherProblem(voucherReference = "B-1", postingAccountIds = both, accounts = accounts))
        assertNull(journalVoucherProblem(voucherReference = null, postingAccountIds = listOf("a2"), accounts = accounts))
    }

    @Test
    fun directBooking_withoutVoucherNumber_showsTheErrorAtTheField_andSendsNothing_whileADraftStillSaves(): Promise<Unit> =
        formTest {
            useTextTemporalInputs()
            val save = routeOf { rpcService<IAccountingService>().saveDraftEntry(JournalEntryInput(LocalDate(2026, 1, 1), "x")) }
            withFetchStub(respond = { r -> if (r.isRpc) r.answerWith("null") else StubResponse() }) { calls ->
                mountedForm("v0631-direct") { root, element ->
                    renderNewEntryForm(root, accounts, emptyList(), emptyList(), emptyList(), false, false, false) {}
                    element().fillBooking()
                    element().buttonNamed("Direkt buchen").click()
                    delay(150)
                    assertEquals(0, calls.size, "no request")
                    assertTrue(element().shownErrors().any { it.contains("Belegnummer") }, "shown: ${element().shownErrors()}")
                    assertNull(window.document.querySelector(".modal.show"), "no confirm dialog")
                    element().buttonNamed("Als Entwurf speichern").click()
                    delay(300)
                    assertEquals(1, calls.toRoute(save).size, "a draft needs no voucher number")
                }
            }
        }

    @Test
    fun directBooking_withVoucherNumber_opensTheDialog_whichNamesTheReversalAndItsLimits(): Promise<Unit> =
        formTest {
            useTextTemporalInputs()
            withFetchStub { _ ->
                mountedForm("v0631-dialog") { root, element ->
                    renderNewEntryForm(root, accounts, emptyList(), emptyList(), emptyList(), false, false, false) {}
                    element().fillBooking()
                    element().typeInto("Belegnummer", "B-1")
                    element().buttonNamed("Direkt buchen").click()
                    awaitModalShown()
                    val text = lastOpenModal().textContent.orEmpty()
                    assertTrue(text.contains("Stornobuchung") && text.contains("bescheinigt"), text)
                    closeOpenModals()
                }
            }
        }

    @Test
    fun postingADraft_withoutVoucherNumberOnACashAccount_explainsInsteadOfOpeningTheDialog(): Promise<Unit> =
        formTest {
            val list = routeOf { rpcService<IAccountingService>().listLedgerAccounts(activeOnly = false) }
            val json = Json.encodeToString(ListSerializer(LedgerAccountDto.serializer()), accounts)
            withFetchStub(respond = { r -> if (r.isRpc) r.answerWith(json) else StubResponse() }) { calls ->
                mountedForm("v0631-draft") { root, element ->
                    renderJournalEntryDetailBody(root, draft(voucher = null), true, onChanged = {}) {}
                    element().buttonNamed("Buchen").click()
                    delay(300)
                    assertEquals(1, calls.size)
                    assertEquals(1, calls.toRoute(list).size, "only the account list is read, nothing is posted")
                    val alert = assertNotNull(element().querySelector("[role=alert]"))
                    assertTrue(alert.textContent.orEmpty().contains("Belegnummer"), alert.textContent.orEmpty())
                    assertNull(window.document.querySelector(".modal.show"), "no confirm dialog")
                }
            }
        }

    @Test
    fun checkboxesInInlineRows_keepTheirOwnHeight() {
        assertTrue(loadA11yStyles())
        withMountedRoot("v0631-checkbox") { root, element ->
            root.inlineFieldRow {
                checkBox(label = "Stornierte Buchungen und Stornos ausblenden")
            }
            val box = element().querySelector("input[type=checkbox]") as HTMLElement
            val height = box.getBoundingClientRect().height
            assertTrue(height in 10.0..25.0, "checkbox height: $height")
        }
    }
}
