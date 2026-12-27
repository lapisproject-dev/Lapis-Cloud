package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntryInput
import network.lapis.cloud.shared.domain.PostingInput
import network.lapis.cloud.shared.domain.PostingSide
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** V1.9.399 (K1): when the request id of the new-booking form stays and when it changes. */
class JournalRequestIdsTest {
    private var counter = 0
    private val ids = JournalRequestIds { "id-${++counter}" }

    private fun input(
        amount: Double,
        description: String = "Buchung",
    ) = JournalEntryInput(
        entryDate = kotlinx.datetime.LocalDate(2026, 3, 1),
        description = description,
        postings =
            listOf(
                PostingInput("a", PostingSide.DEBIT, amount.toDecimal(), GemeinnuetzigkeitSphere.IDEELLER_BEREICH),
                PostingInput("b", PostingSide.CREDIT, amount.toDecimal(), GemeinnuetzigkeitSphere.IDEELLER_BEREICH),
            ),
    )

    @Test
    fun retryAndCancelKeepTheId() {
        val first = ids.forContent(input(10.0))
        assertEquals(first, ids.forContent(input(10.0)))
    }

    @Test
    fun changedContentGetsANewId() {
        val first = ids.forContent(input(10.0))
        val second = ids.forContent(input(11.0))
        assertNotEquals(first, second)
        assertNotEquals(second, ids.forContent(input(11.0, "anders")))
    }

    @Test
    fun resetAfterSuccessGivesANewId() {
        val first = ids.forContent(input(10.0))
        ids.reset()
        assertNotEquals(first, ids.forContent(input(10.0)))
    }
}
