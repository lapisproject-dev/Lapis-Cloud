package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import io.kvision.table.Table
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.OpenItemDirection
import network.lapis.cloud.shared.domain.OpenItemDto
import network.lapis.cloud.shared.domain.OpenItemStatus
import org.w3c.dom.HTMLElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** V1.9.385 -- the reference never breaks inside a word, and the overdue badge wraps under the date instead of squeezing it. */
class OpenItemsRowLayoutDomTest {
    private fun item(daysOverdue: Int) =
        OpenItemDto(
            id = "i-1",
            direction = OpenItemDirection.RECEIVABLE,
            counterpartyName = "Gegenpartei",
            counterpartyKey = "k",
            reference = "RE-2026-0001",
            itemDate = LocalDate(2026, 1, 1),
            dueDate = LocalDate(2026, 2, 1),
            amount = 100.0.toDecimal(),
            openAmount = 100.0.toDecimal(),
            contraAccountId = "acc-1",
            contraAccountNumber = "10000",
            contraAccountName = "Forderungen",
            sphere = GemeinnuetzigkeitSphere.IDEELLER_BEREICH,
            status = OpenItemStatus.OPEN,
            daysOverdue = daysOverdue,
            asOf = LocalDate(2026, 3, 1),
            createdByMemberId = "m-1",
            createdAt = LocalDateTime(2026, 1, 1, 10, 0),
        )

    private fun render(
        id: String,
        daysOverdue: Int,
        block: (HTMLElement) -> Unit,
    ) = withMountedRoot(id) { root, element ->
        val table = Table()
        root.add(table)
        appendOpenItemRow(table, item(daysOverdue), AccountRole.TREASURER, false, { 0 }, {}, {})
        block(element())
    }

    @Test
    fun referenceCellIsNoWrap_andOverdueBadgeSitsInAWrappingContainer() {
        render("open-items-row-layout", 12) { el ->
            val cells = el.querySelectorAll("td")
            val reference = (0 until cells.length).map { cells.item(it) as HTMLElement }.first { it.textContent == "RE-2026-0001" }
            assertTrue(reference.classList.contains("text-nowrap"), reference.className)
            val container = el.querySelector("td .d-flex.flex-wrap.gap-1") as? HTMLElement
            assertNotNull(container, el.innerHTML)
            assertTrue(container.classList.contains("mt-1"))
            assertNotNull(container.querySelector(".badge"), "the overdue badge is inside the container")
        }
    }

    @Test
    fun notOverdue_hasNoBadgeContainer() {
        render("open-items-row-not-overdue", 0) { el ->
            assertEquals(null, el.querySelector("td .d-flex.flex-wrap.gap-1"))
        }
    }
}
