package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.BankStatementLineDto
import network.lapis.cloud.shared.domain.BankStatementLineStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal fun bankLine(
    id: String,
    status: BankStatementLineStatus,
    amount: Double = 25.0,
) = BankStatementLineDto(
    id = id,
    importId = "imp-1",
    bookingDate = LocalDate(2026, 3, 1),
    valueDate = null,
    amount = amount.toDecimal(),
    currency = "EUR",
    counterpartyName = "Zahler $id",
    counterpartyIbanMasked = "DE...4711",
    purpose = "Zweck $id",
    endToEndReference = null,
    bookingText = null,
    status = status,
    matchExplanation = null,
    matchedContributionId = null,
    paymentTransactionId = null,
    resolvedByDisplayName = null,
    resolvedAt = null,
    resolutionNote = null,
)

/** V1.9.355: the pure "next open line" rule. */
class BankImportNextOpenLineTest {
    private val lines =
        listOf(
            bankLine("a", BankStatementLineStatus.UNMATCHED),
            bankLine("b", BankStatementLineStatus.POSTED),
            bankLine("c", BankStatementLineStatus.SUGGESTED),
            bankLine("d", BankStatementLineStatus.IGNORED),
            bankLine("e", BankStatementLineStatus.AMBIGUOUS),
        )

    @Test
    fun firstOpenAfterTheCurrentLine_inDisplayOrder() {
        assertEquals("c", nextOpenLine(lines, "a")?.id)
        assertEquals("c", nextOpenLine(lines, "b")?.id)
        assertEquals("e", nextOpenLine(lines, "c")?.id)
    }

    @Test
    fun wrapsAroundToTheStart() {
        assertEquals("a", nextOpenLine(lines, "e")?.id)
    }

    @Test
    fun noOtherOpenLine_isNull() {
        val one = listOf(bankLine("a", BankStatementLineStatus.UNMATCHED), bankLine("b", BankStatementLineStatus.POSTED))
        assertNull(nextOpenLine(one, "a"))
        assertNull(nextOpenLine(emptyList(), "a"))
    }
}
