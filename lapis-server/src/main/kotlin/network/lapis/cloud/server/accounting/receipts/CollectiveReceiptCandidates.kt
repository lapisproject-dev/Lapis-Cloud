package network.lapis.cloud.server.accounting.receipts

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.accounting.journal.JournalEntryOriginResolver
import network.lapis.cloud.server.accounting.journal.JournalOrigin
import network.lapis.cloud.server.accounting.journal.ReversedPairs
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.shared.domain.CollectiveReceiptExclusionReason
import network.lapis.cloud.shared.domain.DonationReceiptKind
import network.lapis.cloud.shared.domain.JournalEntryStatus
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.select
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import kotlin.uuid.Uuid

private const val CHUNK = 1_000

internal data class CandidateEntry(
    val entryId: Uuid,
    val donorMemberId: Uuid,
    val entryDate: LocalDate,
    val amount: BigDecimal,
)

internal data class CandidateResult(
    val byDonor: Map<Uuid, List<CandidateEntry>>,
    val exclusions: Map<CollectiveReceiptExclusionReason, Int>,
)

/**
 * V1.9.400 -- the ONE selection rule of a collective receipt, used by the preview, the start and the worker: a POSTED entry of the year with a
 * member donor, no reversal and not reversed, not certified yet, with a positive net INCOME amount. Contributions carry no donor and external
 * donors have no member id, so neither is ever selected. Inside the caller's transaction.
 */
internal object CollectiveReceiptCandidates {
    fun evaluate(year: Int): CandidateResult =
        evaluateWhere(
            (JournalEntryTable.status eq JournalEntryStatus.POSTED) and JournalEntryTable.donorMemberId.isNotNull() and
                (JournalEntryTable.entryDate greaterEq LocalDate(year, 1, 1)) and
                (JournalEntryTable.entryDate lessEq LocalDate(year, 12, 31)),
        )

    /** The same rule for a fixed set of entries (the worker's re-check of the frozen list). */
    fun evaluateEntries(entryIds: Collection<Uuid>): CandidateResult {
        val results =
            entryIds.distinct().chunked(CHUNK).map { chunk ->
                evaluateWhere(
                    (JournalEntryTable.id inList chunk) and (JournalEntryTable.status eq JournalEntryStatus.POSTED) and
                        JournalEntryTable.donorMemberId.isNotNull(),
                )
            }
        return CandidateResult(
            byDonor = results.flatMap { it.byDonor.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.flatten() },
            exclusions = emptyMap(),
        )
    }

    private data class Row(
        val id: Uuid,
        val donor: Uuid,
        val date: LocalDate,
        val origin: String?,
        val voucher: String?,
    )

    private fun evaluateWhere(condition: Op<Boolean>): CandidateResult {
        val rows =
            JournalEntryTable
                .select(
                    JournalEntryTable.id,
                    JournalEntryTable.donorMemberId,
                    JournalEntryTable.entryDate,
                    JournalEntryTable.origin,
                    JournalEntryTable.voucherReference,
                ).where { condition }
                .map {
                    Row(
                        id = it[JournalEntryTable.id],
                        donor = requireNotNull(it[JournalEntryTable.donorMemberId]),
                        date = it[JournalEntryTable.entryDate],
                        origin = it[JournalEntryTable.origin],
                        voucher = it[JournalEntryTable.voucherReference],
                    )
                }
        if (rows.isEmpty()) return CandidateResult(byDonor = emptyMap(), exclusions = emptyMap())
        val ids = rows.map { it.id }
        val origins =
            JournalEntryOriginResolver.resolve(
                stored = rows.associate { it.id to it.origin },
                vouchers = rows.associate { it.id to it.voucher },
            )
        val paired = ReversedPairs.excludedEntryIds(ids)
        val registered = DonationReceiptRegister.statusOf(ids)
        val amounts = DonationAmount.netIncomeByEntry(ids)
        val exclusions = mutableMapOf<CollectiveReceiptExclusionReason, Int>()
        val selected = mutableListOf<CandidateEntry>()
        rows.forEach { row ->
            val amount = amounts[row.id] ?: BigDecimal.ZERO
            val reason =
                when {
                    row.id in paired || origins[row.id] == JournalOrigin.REVERSAL -> CollectiveReceiptExclusionReason.REVERSED_PAIR
                    registered[row.id]?.kind == DonationReceiptKind.SINGLE -> CollectiveReceiptExclusionReason.SINGLE
                    registered[row.id] != null -> CollectiveReceiptExclusionReason.COLLECTIVE
                    amount <= BigDecimal.ZERO -> CollectiveReceiptExclusionReason.NO_INCOME
                    else -> null
                }
            if (reason == null) {
                selected +=
                    CandidateEntry(
                        entryId = row.id,
                        donorMemberId = row.donor,
                        entryDate = row.date,
                        amount = amount.setScale(2, RoundingMode.HALF_UP),
                    )
            } else {
                exclusions.merge(reason, 1, Int::plus)
            }
        }
        val byDonor =
            selected.groupBy { it.donorMemberId }.mapValues { (_, list) ->
                list.sortedWith(compareBy({ it.entryDate }, { it.entryId.toString() }))
            }
        return CandidateResult(byDonor = byDonor, exclusions = exclusions)
    }

    /** SHA-256 over the selected entries with their amounts and the donors that need a decision; a new digest per call. */
    fun fingerprint(
        result: CandidateResult,
        warnedDonors: Set<Uuid>,
    ): String {
        val entries =
            result.byDonor.values
                .flatten()
                .map { "${it.entryId}|${it.amount.toPlainString()}|${it.donorMemberId}" }
                .sorted()
        val warned = warnedDonors.map { it.toString() }.sorted()
        return sha256((entries + "--" + warned).joinToString("\n"))
    }

    fun sha256(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
