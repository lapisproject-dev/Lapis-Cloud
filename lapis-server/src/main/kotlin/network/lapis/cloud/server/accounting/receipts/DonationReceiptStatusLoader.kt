package network.lapis.cloud.server.accounting.receipts

import network.lapis.cloud.shared.domain.DonationReceiptStatusDto
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.uuid.Uuid

private const val CHUNK = 1_000

/** V1.9.400 -- the receipt states of a page of journal entries in a fixed number of queries. Inside the caller's transaction. */
internal object DonationReceiptStatusLoader {
    fun load(entryIds: Collection<Uuid>): Map<Uuid, DonationReceiptStatusDto> {
        val rows = DonationReceiptRegister.statusOf(entryIds)
        if (rows.isEmpty()) return emptyMap()
        val years =
            rows.values
                .mapNotNull { it.collectiveReceiptId }
                .distinct()
                .chunked(CHUNK)
                .flatMap { chunk ->
                    CollectiveReceiptTable
                        .select(CollectiveReceiptTable.id, CollectiveReceiptTable.calendarYear)
                        .where { CollectiveReceiptTable.id inList chunk }
                        .map { it[CollectiveReceiptTable.id] to it[CollectiveReceiptTable.calendarYear] }
                }.toMap()
        return rows.mapValues { (_, row) -> DonationReceiptRegister.toDto(row = row, collectiveYear = years[row.collectiveReceiptId]) }
    }
}
