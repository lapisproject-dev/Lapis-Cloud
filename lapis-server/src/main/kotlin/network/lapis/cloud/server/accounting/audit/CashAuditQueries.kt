package network.lapis.cloud.server.accounting.audit

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.accounting.journal.JournalEntryReversalTable
import network.lapis.cloud.server.db.generated.BankAccountTable
import network.lapis.cloud.server.db.generated.BankStatementImportTable
import network.lapis.cloud.server.db.generated.BankStatementLineTable
import network.lapis.cloud.server.db.generated.CostCenterTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.LedgerAccountTable
import network.lapis.cloud.server.db.generated.OpenItemSettlementTable
import network.lapis.cloud.server.db.generated.OpenItemTable
import network.lapis.cloud.server.db.generated.PaymentTransactionTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.rpc.GeneralLedgerCalculator
import network.lapis.cloud.shared.domain.BankStatementLineStatus
import network.lapis.cloud.shared.domain.CashAuditAccountDto
import network.lapis.cloud.shared.domain.CashAuditBankLineDto
import network.lapis.cloud.shared.domain.CashAuditBankLinePageDto
import network.lapis.cloud.shared.domain.CashAuditCostCenterDto
import network.lapis.cloud.shared.domain.CashAuditJournalEntryDto
import network.lapis.cloud.shared.domain.CashAuditJournalPageDto
import network.lapis.cloud.shared.domain.CashAuditOpenItemDto
import network.lapis.cloud.shared.domain.CashAuditOpenItemPageDto
import network.lapis.cloud.shared.domain.CashAuditPostingDto
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.OpenItemStatus
import network.lapis.cloud.shared.domain.PostingSide
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.core.wrapAsExpression
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.uuid.Uuid

private const val CHUNK = 1_000
private const val MAX_PAGE = 200

/**
 * V1.9.400 -- the reads of the cash audit, every one bounded by the [CashAuditScope] year. Data-minimised on purpose: no acting person, no
 * counterparty (except the narrow open-item case), no IBAN, no purpose text. Read only, inside the caller's transaction.
 */
internal object CashAuditQueries {
    fun pageSize(limit: Int): Int = limit.coerceIn(1, MAX_PAGE)

    private fun postedInYear(scope: CashAuditScope): Op<Boolean> =
        (JournalEntryTable.status eq JournalEntryStatus.POSTED) and
            (JournalEntryTable.entryDate greaterEq scope.from) and (JournalEntryTable.entryDate lessEq scope.through)

    /** Keyset page by (entry date, id), ascending. */
    fun journalPage(
        scope: CashAuditScope,
        afterDate: LocalDate?,
        afterId: Uuid?,
        limit: Int,
    ): CashAuditJournalPageDto {
        var condition = postedInYear(scope)
        if (afterDate != null && afterId != null) {
            condition =
                condition and
                (
                    (JournalEntryTable.entryDate greater afterDate) or
                        ((JournalEntryTable.entryDate eq afterDate) and (JournalEntryTable.id greater afterId))
                )
        }
        val size = pageSize(limit)
        val rows =
            JournalEntryTable
                .selectAll()
                .where { condition }
                .orderBy(JournalEntryTable.entryDate to SortOrder.ASC, JournalEntryTable.id to SortOrder.ASC)
                .limit(size + 1)
                .toList()
        val page = rows.take(size)
        val more = rows.size > size
        return CashAuditJournalPageDto(
            entries = toEntries(page),
            nextAfterDate = page.lastOrNull()?.get(JournalEntryTable.entryDate)?.takeIf { more },
            nextAfterId =
                page
                    .lastOrNull()
                    ?.get(JournalEntryTable.id)
                    ?.toString()
                    ?.takeIf { more },
        )
    }

    /** `null` when the entry is not a posted entry of the audited year. */
    fun journalEntry(
        scope: CashAuditScope,
        entryId: Uuid,
    ): CashAuditJournalEntryDto? {
        val rows =
            JournalEntryTable
                .selectAll()
                .where { (JournalEntryTable.id eq entryId) and postedInYear(scope) }
                .toList()
        return toEntries(rows).singleOrNull()
    }

    /** Every posted entry of the year, for the CSV export (keyset walk). */
    fun allEntries(scope: CashAuditScope): List<CashAuditJournalEntryDto> {
        val result = mutableListOf<CashAuditJournalEntryDto>()
        var date: LocalDate? = null
        var id: Uuid? = null
        do {
            val page = journalPage(scope = scope, afterDate = date, afterId = id, limit = MAX_PAGE)
            result += page.entries
            date = page.nextAfterDate
            id = page.nextAfterId?.let { Uuid.parse(it) }
        } while (date != null)
        return result
    }

    private fun toEntries(rows: List<ResultRow>): List<CashAuditJournalEntryDto> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it[JournalEntryTable.id] }
        val postings =
            ids
                .chunked(CHUNK)
                .flatMap { chunk ->
                    (PostingTable innerJoin LedgerAccountTable leftJoin CostCenterTable)
                        .selectAll()
                        .where { PostingTable.journalEntryId inList chunk }
                        .toList()
                }.groupBy { it[PostingTable.journalEntryId] }
        val links =
            ids.chunked(CHUNK).flatMap { chunk ->
                JournalEntryReversalTable
                    .selectAll()
                    .where {
                        (JournalEntryReversalTable.reversedEntryId inList chunk) or (JournalEntryReversalTable.reversalEntryId inList chunk)
                    }.toList()
            }
        val reversedBy = links.associate { it[JournalEntryReversalTable.reversedEntryId] to it[JournalEntryReversalTable.reversalEntryId] }
        val reversalOf = links.associate { it[JournalEntryReversalTable.reversalEntryId] to it[JournalEntryReversalTable.reversedEntryId] }
        return rows.map { row ->
            val id = row[JournalEntryTable.id]
            CashAuditJournalEntryDto(
                id = id.toString(),
                entryDate = row[JournalEntryTable.entryDate],
                description = row[JournalEntryTable.description],
                voucherReference = row[JournalEntryTable.voucherReference],
                reversedByEntryId = reversedBy[id]?.toString(),
                reversalOfEntryId = reversalOf[id]?.toString(),
                postings =
                    postings[id]
                        .orEmpty()
                        .sortedWith(compareBy({ it[PostingTable.side].ordinal }, { it[LedgerAccountTable.accountNumber] }))
                        .map {
                            CashAuditPostingDto(
                                accountNumber = it[LedgerAccountTable.accountNumber],
                                accountName = it[LedgerAccountTable.name],
                                side = it[PostingTable.side],
                                amount = it[PostingTable.amount],
                                sphere = it[PostingTable.sphere],
                                costCenterName = it.getOrNull(CostCenterTable.name),
                            )
                        },
            )
        }
    }

    private data class Sums(
        val debit: BigDecimal = BigDecimal.ZERO,
        val credit: BigDecimal = BigDecimal.ZERO,
    ) {
        fun plus(
            side: PostingSide,
            amount: BigDecimal,
        ) = if (side == PostingSide.DEBIT) copy(debit = debit + amount) else copy(credit = credit + amount)
    }

    private fun accountSums(condition: Op<Boolean>): Map<Uuid, Sums> {
        val total = PostingTable.amount.sum()
        return (PostingTable innerJoin JournalEntryTable)
            .select(PostingTable.ledgerAccountId, PostingTable.side, total)
            .where { condition }
            .groupBy(PostingTable.ledgerAccountId, PostingTable.side)
            .fold(mutableMapOf<Uuid, Sums>()) { acc, row ->
                val account = row[PostingTable.ledgerAccountId]
                acc[account] = (acc[account] ?: Sums()).plus(side = row[PostingTable.side], amount = row[total] ?: BigDecimal.ZERO)
                acc
            }
    }

    /** Cumulative balances "as of 1 January" and "as of 31 December" plus the debit and credit sums of the year. */
    fun accounts(scope: CashAuditScope): List<CashAuditAccountDto> {
        val before =
            accountSums((JournalEntryTable.status eq JournalEntryStatus.POSTED) and (JournalEntryTable.entryDate less scope.from))
        val inYear = accountSums(postedInYear(scope))
        return LedgerAccountTable
            .selectAll()
            .orderBy(LedgerAccountTable.accountNumber to SortOrder.ASC)
            .map { row ->
                val id = row[LedgerAccountTable.id]
                val type = row[LedgerAccountTable.type]
                val normal = GeneralLedgerCalculator.normalBalanceSideOf(type)

                fun net(sums: Sums) = if (normal == PostingSide.DEBIT) sums.debit - sums.credit else sums.credit - sums.debit
                val opening = net(before[id] ?: Sums())
                val year = inYear[id] ?: Sums()
                CashAuditAccountDto(
                    accountNumber = row[LedgerAccountTable.accountNumber],
                    name = row[LedgerAccountTable.name],
                    type = type,
                    active = row[LedgerAccountTable.active],
                    openingBalance = money(opening),
                    closingBalance = money(opening + net(year)),
                    debitTotal = money(year.debit),
                    creditTotal = money(year.credit),
                )
            }
    }

    fun costCenters(scope: CashAuditScope): List<CashAuditCostCenterDto> {
        val total = PostingTable.amount.sum()
        val sums =
            (PostingTable innerJoin JournalEntryTable)
                .select(PostingTable.costCenterId, PostingTable.side, total)
                .where { postedInYear(scope) }
                .groupBy(PostingTable.costCenterId, PostingTable.side)
                .fold(mutableMapOf<Uuid, Sums>()) { acc, row ->
                    val center = row[PostingTable.costCenterId]
                    if (center != null) {
                        acc[center] = (acc[center] ?: Sums()).plus(side = row[PostingTable.side], amount = row[total] ?: BigDecimal.ZERO)
                    }
                    acc
                }
        return CostCenterTable
            .selectAll()
            .orderBy(CostCenterTable.code to SortOrder.ASC)
            .map { row ->
                val s = sums[row[CostCenterTable.id]] ?: Sums()
                CashAuditCostCenterDto(
                    code = row[CostCenterTable.code],
                    name = row[CostCenterTable.name],
                    debitTotal = money(s.debit),
                    creditTotal = money(s.credit),
                )
            }
    }

    fun bankLines(
        scope: CashAuditScope,
        afterDate: LocalDate?,
        afterId: Uuid?,
        limit: Int,
    ): CashAuditBankLinePageDto {
        var condition: Op<Boolean> =
            (BankStatementLineTable.bookingDate greaterEq scope.from) and (BankStatementLineTable.bookingDate lessEq scope.through)
        if (afterDate != null && afterId != null) {
            condition =
                condition and
                (
                    (BankStatementLineTable.bookingDate greater afterDate) or
                        ((BankStatementLineTable.bookingDate eq afterDate) and (BankStatementLineTable.id greater afterId))
                )
        }
        val size = pageSize(limit)
        val rows =
            (BankStatementLineTable innerJoin BankStatementImportTable)
                .select(
                    BankStatementLineTable.id,
                    BankStatementLineTable.bookingDate,
                    BankStatementLineTable.amount,
                    BankStatementLineTable.status,
                    BankStatementLineTable.paymentTransactionId,
                    BankStatementImportTable.bankAccountId,
                ).where { condition }
                .orderBy(BankStatementLineTable.bookingDate to SortOrder.ASC, BankStatementLineTable.id to SortOrder.ASC)
                .limit(size + 1)
                .toList()
        val page = rows.take(size)
        val more = rows.size > size
        val labels =
            BankAccountTable
                .select(BankAccountTable.id, BankAccountTable.label)
                .associate { it[BankAccountTable.id] to it[BankAccountTable.label] }
        val vouchers = paymentVouchers(page.mapNotNull { it[BankStatementLineTable.paymentTransactionId] })
        return CashAuditBankLinePageDto(
            lines =
                page.map {
                    CashAuditBankLineDto(
                        id = it[BankStatementLineTable.id].toString(),
                        bookingDate = it[BankStatementLineTable.bookingDate],
                        bankAccountLabel = it[BankStatementImportTable.bankAccountId]?.let { id -> labels[id] }.orEmpty(),
                        amount = it[BankStatementLineTable.amount],
                        assigned = it[BankStatementLineTable.status] == BankStatementLineStatus.POSTED,
                        voucherReference = it[BankStatementLineTable.paymentTransactionId]?.let { id -> vouchers[id] },
                    )
                },
            nextAfterDate = page.lastOrNull()?.get(BankStatementLineTable.bookingDate)?.takeIf { more },
            nextAfterId =
                page
                    .lastOrNull()
                    ?.get(BankStatementLineTable.id)
                    ?.toString()
                    ?.takeIf { more },
        )
    }

    private fun paymentVouchers(transactionIds: List<Uuid>): Map<Uuid, String> =
        transactionIds
            .chunked(CHUNK)
            .flatMap { chunk ->
                (PaymentTransactionTable innerJoin JournalEntryTable)
                    .select(PaymentTransactionTable.id, JournalEntryTable.voucherReference)
                    .where { PaymentTransactionTable.id inList chunk }
                    .mapNotNull { row ->
                        row[JournalEntryTable.voucherReference]?.let { row[PaymentTransactionTable.id] to it }
                    }
            }.toMap()

    /**
     * Items dated in the year, plus earlier ones still open on 31 December. The remaining amount is as of 31 December. The counterparty
     * is only shown when its name already stands in the booking text the auditor can read anyway.
     */
    fun openItems(
        scope: CashAuditScope,
        afterDate: LocalDate?,
        afterId: Uuid?,
        limit: Int,
    ): CashAuditOpenItemPageDto {
        // Filter and keyset cursor are SQL: one call reads at most one page (plus one row), never the whole history.
        val settledThrough =
            wrapAsExpression<BigDecimal>(
                OpenItemSettlementTable
                    .select(OpenItemSettlementTable.amount.sum())
                    .where {
                        (OpenItemSettlementTable.openItemId eq OpenItemTable.id) and
                            OpenItemSettlementTable.reversedAt.isNull() and
                            (OpenItemSettlementTable.settledOn lessEq scope.through)
                    },
            )
        val stillOpen =
            (OpenItemTable.status neq OpenItemStatus.CANCELLED) and
                (settledThrough.isNull() or (OpenItemTable.amount greater settledThrough))
        var condition: Op<Boolean> =
            (OpenItemTable.itemDate lessEq scope.through) and ((OpenItemTable.itemDate greaterEq scope.from) or stillOpen)
        if (afterDate != null && afterId != null) {
            condition =
                condition and
                (
                    (OpenItemTable.itemDate greater afterDate) or
                        ((OpenItemTable.itemDate eq afterDate) and (OpenItemTable.id greater afterId))
                )
        }
        val size = pageSize(limit)
        val rows =
            OpenItemTable
                .selectAll()
                .where { condition }
                .orderBy(OpenItemTable.itemDate to SortOrder.ASC, OpenItemTable.id to SortOrder.ASC)
                .limit(size + 1)
                .toList()
        val page = rows.take(size)
        val more = rows.size > size
        val settled = mutableMapOf<Uuid, BigDecimal>()
        OpenItemSettlementTable
            .select(OpenItemSettlementTable.openItemId, OpenItemSettlementTable.amount)
            .where {
                (OpenItemSettlementTable.openItemId inList page.map { it[OpenItemTable.id] }) and
                    OpenItemSettlementTable.reversedAt.isNull() and
                    (OpenItemSettlementTable.settledOn lessEq scope.through)
            }.forEach {
                settled.merge(it[OpenItemSettlementTable.openItemId], it[OpenItemSettlementTable.amount], BigDecimal::add)
            }

        fun remaining(row: ResultRow): BigDecimal = row[OpenItemTable.amount] - (settled[row[OpenItemTable.id]] ?: BigDecimal.ZERO)

        val entryIds = page.mapNotNull { it[OpenItemTable.creationJournalEntryId] }
        val entries =
            entryIds
                .chunked(CHUNK)
                .flatMap { chunk ->
                    JournalEntryTable
                        .select(JournalEntryTable.id, JournalEntryTable.description, JournalEntryTable.voucherReference)
                        .where { JournalEntryTable.id inList chunk }
                        .toList()
                }.associateBy { it[JournalEntryTable.id] }
        return CashAuditOpenItemPageDto(
            items =
                page.map { row ->
                    val entry = row[OpenItemTable.creationJournalEntryId]?.let { entries[it] }
                    val name = row[OpenItemTable.counterpartyName]
                    CashAuditOpenItemDto(
                        id = row[OpenItemTable.id].toString(),
                        documentDate = row[OpenItemTable.itemDate],
                        dueDate = row[OpenItemTable.dueDate],
                        amount = row[OpenItemTable.amount],
                        remainingAmount = money(remaining(row)),
                        status = row[OpenItemTable.status],
                        voucherReference = entry?.get(JournalEntryTable.voucherReference),
                        counterpartyLabel =
                            name.takeIf {
                                it.isNotBlank() && entry?.get(JournalEntryTable.description)?.contains(it, ignoreCase = true) == true
                            },
                    )
                },
            nextAfterDate = page.lastOrNull()?.get(OpenItemTable.itemDate)?.takeIf { more },
            nextAfterId =
                page
                    .lastOrNull()
                    ?.get(OpenItemTable.id)
                    ?.toString()
                    ?.takeIf { more },
        )
    }

    private fun money(value: BigDecimal): BigDecimal = value.setScale(2, RoundingMode.HALF_UP)
}
