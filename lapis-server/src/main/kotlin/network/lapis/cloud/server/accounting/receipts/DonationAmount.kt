package network.lapis.cloud.server.accounting.receipts

import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.shared.domain.LedgerAccountType
import network.lapis.cloud.shared.domain.PostingSide
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import kotlin.uuid.Uuid

private const val CHUNK = 1_000

/**
 * V1.9.400 -- the one definition of "the donation amount of an entry": the postings against INCOME accounts, netted by side (an INCOME
 * account grows on the credit side, so a correction booked as a debit reduces the amount). Shared by the individual and the collective receipt.
 */
internal object DonationAmount {
    fun netIncome(entryId: Uuid): BigDecimal = netIncomeByEntry(listOf(entryId))[entryId] ?: BigDecimal.ZERO

    /** Only entries with at least one INCOME posting appear. Inside the caller's transaction. */
    fun netIncomeByEntry(entryIds: Collection<Uuid>): Map<Uuid, BigDecimal> {
        val result = mutableMapOf<Uuid, BigDecimal>()
        entryIds.distinct().chunked(CHUNK).forEach { chunk ->
            (PostingTable innerJoin LedgerAccountTable)
                .selectAll()
                .where { (PostingTable.journalEntryId inList chunk) and (LedgerAccountTable.type eq LedgerAccountType.INCOME) }
                .forEach { row ->
                    val signed =
                        when (row[PostingTable.side]) {
                            PostingSide.CREDIT -> row[PostingTable.amount]
                            PostingSide.DEBIT -> row[PostingTable.amount].negate()
                        }
                    result.merge(row[PostingTable.journalEntryId], signed, BigDecimal::add)
                }
        }
        return result
    }
}
