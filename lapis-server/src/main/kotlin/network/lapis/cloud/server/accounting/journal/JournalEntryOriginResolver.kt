package network.lapis.cloud.server.accounting.journal

import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.OpenItemNettingTable
import network.lapis.cloud.server.db.generated.OpenItemSettlementTable
import network.lapis.cloud.server.db.generated.OpenItemTable
import network.lapis.cloud.server.db.generated.PaymentTransactionTable
import network.lapis.cloud.server.db.generated.ReceivableDunningNoticeTable
import network.lapis.cloud.server.db.generated.SepaDebitItemTable
import network.lapis.cloud.server.db.generated.TravelExpenseLtrPayoutTable
import network.lapis.cloud.server.db.generated.TravelExpenseReportTable
import network.lapis.cloud.server.db.generated.VolunteerAllowancePaymentTable
import network.lapis.cloud.shared.domain.PaymentIntent
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.uuid.Uuid

private const val CHUNK = 1_000

private const val UUID_PATTERN = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"

/** Vouchers the bridges generate themselves, for old rows without any back reference. */
private val VOUCHER_ORIGINS: List<Pair<Regex, JournalOrigin>> =
    listOf(
        Regex("^CONTRIB-$UUID_PATTERN$") to JournalOrigin.CONTRIBUTION,
        Regex("^KA-[0-9a-fA-F]{8}-[0-9]+$") to JournalOrigin.CONTRIBUTION,
        Regex("^DONATION-$UUID_PATTERN$") to JournalOrigin.DONATION,
        Regex("^EVENT-FEE-$UUID_PATTERN$") to JournalOrigin.EVENT_FEE,
        Regex("^TRAVEL-$UUID_PATTERN$") to JournalOrigin.TRAVEL_EXPENSE,
        Regex("^VOLALLOW-$UUID_PATTERN$") to JournalOrigin.VOLUNTEER_ALLOWANCE,
    )

/**
 * V1.9.399: where an entry comes from. New rows carry `journal_entry.origin`; for older rows it is derived from the tables that point at
 * the entry. Anything without a trace is MANUAL. Read only, inside the caller's transaction.
 */
internal object JournalEntryOriginResolver {
    /** [stored] maps each entry id to its `origin` column (null on old rows), [vouchers] to its voucher reference. */
    fun resolve(
        stored: Map<Uuid, String?>,
        vouchers: Map<Uuid, String?>,
    ): Map<Uuid, JournalOrigin> {
        val result = mutableMapOf<Uuid, JournalOrigin>()
        stored.forEach { (id, value) -> if (value != null) result[id] = JournalOrigin.valueOf(value) }
        val open = stored.keys.filter { stored[it] == null }
        if (open.isEmpty()) return result

        // First hit wins: the more specific sources come first.
        fun mark(
            ids: Iterable<Uuid?>,
            origin: JournalOrigin,
        ) = ids.filterNotNull().forEach { result.putIfAbsent(it, origin) }

        open.chunked(CHUNK).forEach { chunk ->
            mark(linkedReversals(chunk), JournalOrigin.REVERSAL)
            mark(
                referenced(table = ReceivableDunningNoticeTable, column = ReceivableDunningNoticeTable.feeJournalEntryId, ids = chunk),
                JournalOrigin.DUNNING_FEE,
            )
            mark(referenced(table = OpenItemTable, column = OpenItemTable.creationJournalEntryId, ids = chunk), JournalOrigin.OPEN_ITEM)
            mark(referenced(table = OpenItemTable, column = OpenItemTable.cancellationJournalEntryId, ids = chunk), JournalOrigin.REVERSAL)
            mark(
                referenced(table = OpenItemSettlementTable, column = OpenItemSettlementTable.journalEntryId, ids = chunk),
                JournalOrigin.OPEN_ITEM,
            )
            mark(
                referenced(table = OpenItemSettlementTable, column = OpenItemSettlementTable.reversalJournalEntryId, ids = chunk),
                JournalOrigin.REVERSAL,
            )
            mark(
                referenced(table = OpenItemNettingTable, column = OpenItemNettingTable.journalEntryId, ids = chunk),
                JournalOrigin.OPEN_ITEM,
            )
            mark(
                referenced(table = OpenItemNettingTable, column = OpenItemNettingTable.reversalJournalEntryId, ids = chunk),
                JournalOrigin.REVERSAL,
            )
            mark(
                referenced(table = TravelExpenseReportTable, column = TravelExpenseReportTable.postedJournalEntryId, ids = chunk),
                JournalOrigin.TRAVEL_EXPENSE,
            )
            mark(
                TravelExpenseLtrPayoutTable
                    .select(TravelExpenseLtrPayoutTable.journalEntryId)
                    .where { TravelExpenseLtrPayoutTable.journalEntryId inList chunk }
                    .map { it[TravelExpenseLtrPayoutTable.journalEntryId] },
                JournalOrigin.TRAVEL_LTR,
            )
            mark(
                referenced(table = TravelExpenseLtrPayoutTable, column = TravelExpenseLtrPayoutTable.reversalJournalEntryId, ids = chunk),
                JournalOrigin.REVERSAL,
            )
            mark(
                referenced(
                    table = VolunteerAllowancePaymentTable,
                    column = VolunteerAllowancePaymentTable.postedJournalEntryId,
                    ids = chunk,
                ),
                JournalOrigin.VOLUNTEER_ALLOWANCE,
            )
            mark(
                referenced(table = SepaDebitItemTable, column = SepaDebitItemTable.journalEntryId, ids = chunk),
                JournalOrigin.CONTRIBUTION,
            )
            PaymentTransactionTable
                .select(PaymentTransactionTable.journalEntryId, PaymentTransactionTable.intent)
                .where { PaymentTransactionTable.journalEntryId inList chunk }
                .forEach { row ->
                    val origin =
                        when (row[PaymentTransactionTable.intent]) {
                            PaymentIntent.CONTRIBUTION -> JournalOrigin.CONTRIBUTION
                            PaymentIntent.DONATION -> JournalOrigin.DONATION
                            PaymentIntent.EVENT_FEE -> JournalOrigin.EVENT_FEE
                        }
                    mark(listOf(row[PaymentTransactionTable.journalEntryId]), origin)
                }
        }
        open.forEach { id ->
            val voucher = vouchers[id]
            val byVoucher = voucher?.let { v -> VOUCHER_ORIGINS.firstOrNull { it.first.matches(v) }?.second }
            result.putIfAbsent(id, byVoucher ?: JournalOrigin.MANUAL)
        }
        return result
    }

    /** The origin of one stored entry. */
    fun resolve(entryId: Uuid): JournalOrigin {
        val row =
            JournalEntryTable
                .select(JournalEntryTable.id, JournalEntryTable.origin, JournalEntryTable.voucherReference)
                .where { JournalEntryTable.id inList listOf(entryId) }
                .single()
        return resolve(
            stored = mapOf(entryId to row[JournalEntryTable.origin]),
            vouchers = mapOf(entryId to row[JournalEntryTable.voucherReference]),
        ).getValue(entryId)
    }

    private fun linkedReversals(ids: List<Uuid>): List<Uuid> =
        JournalEntryReversalTable
            .select(JournalEntryReversalTable.reversalEntryId)
            .where { JournalEntryReversalTable.reversalEntryId inList ids }
            .map { it[JournalEntryReversalTable.reversalEntryId] }

    private fun referenced(
        table: Table,
        column: Column<Uuid?>,
        ids: List<Uuid>,
    ): List<Uuid?> = table.select(column).where { column inList ids }.map { it[column] }
}
