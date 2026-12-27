package network.lapis.cloud.server.accounting.journal

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.accounting.fiscal.FiscalPeriodLock
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.rpc.JournalEntryBalance
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.DonorCategory
import network.lapis.cloud.shared.domain.GemeinnuetzigkeitSphere
import network.lapis.cloud.shared.domain.JournalEntrySnapshot
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.PostingInput
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.domain.PostingSnapshot
import network.lapis.cloud.shared.domain.VatRate
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.jdbc.insert
import java.math.BigDecimal
import kotlin.uuid.Uuid

/** V1.9.399: where a journal entry comes from. Stored as `journal_entry.origin`; NULL there means "booked before V1.9.399". */
internal enum class JournalOrigin {
    MANUAL,
    CONTRIBUTION,
    DONATION,
    EVENT_FEE,
    OPEN_ITEM,
    DUNNING_FEE,
    TRAVEL_EXPENSE,
    TRAVEL_LTR,
    VOLUNTEER_ALLOWANCE,
    REVERSAL,
}

/**
 * One posting line. [vatAmount] null = the caller does not deal with VAT (all bridges): 0 is stored and the audit snapshot carries no
 * VAT amount, exactly as before.
 */
internal data class PostingWrite(
    val ledgerAccountId: Uuid,
    val side: PostingSide,
    val amount: BigDecimal,
    val sphere: GemeinnuetzigkeitSphere,
    val costCenterId: Uuid? = null,
    val vatRate: VatRate = VatRate.UNCLASSIFIED,
    val vatAmount: BigDecimal? = null,
)

internal data class ReversalLink(
    val reversedEntryId: Uuid,
    val reason: String?,
)

internal data class JournalEntryWrite(
    val entryDate: LocalDate,
    val description: String,
    val voucherReference: String?,
    val createdBy: Uuid,
    val actorRole: AccountRole,
    val status: JournalEntryStatus,
    val postedAt: LocalDateTime?,
    val origin: JournalOrigin,
    val postings: List<PostingWrite>,
    val donorMemberId: Uuid? = null,
    val externalDonorId: Uuid? = null,
    val donorCategory: DonorCategory? = null,
    val regionalChapterId: Uuid? = null,
    val clientRequestId: Uuid? = null,
    val clientRequestFingerprint: String? = null,
    val reversal: ReversalLink? = null,
)

/**
 * V1.9.399 (audit REL-10): the ONLY place that inserts `journal_entry` and `posting` rows (`JournalWriterTripwireTest`). It is the floor
 * under every caller: closed fiscal years, balance (POSTED only), amounts, scale and text lengths. Business guards that need their own
 * error texts (cash register, active accounts, party donation law, VAT) stay with the callers.
 */
internal object JournalEntryWriter {
    /**
     * Inside the caller's transaction. Order: period lock, checks, entry, postings, reversal link, audit entry. The audit entry is the
     * LAST statement: callers must not take row locks after this call (audit chain lock order).
     */
    fun insert(write: JournalEntryWrite): Uuid {
        FiscalPeriodLock.requireOpen(entryDate = write.entryDate)
        requireValid(write)

        val id = Uuid.random()
        JournalEntryTable.insert {
            it[JournalEntryTable.id] = id
            it[entryDate] = write.entryDate
            it[description] = write.description
            it[voucherReference] = write.voucherReference
            it[createdBy] = write.createdBy
            it[status] = write.status
            it[postedAt] = write.postedAt
            it[createdAt] = DbClock.nowLocalDateTime()
            it[donorMemberId] = write.donorMemberId
            it[externalDonorId] = write.externalDonorId
            it[donorCategory] = write.donorCategory
            it[regionalChapterId] = write.regionalChapterId
            it[clientRequestId] = write.clientRequestId
            it[clientRequestFingerprint] = write.clientRequestFingerprint
            it[origin] = write.origin.name
        }
        write.postings.forEach { line ->
            PostingTable.insert {
                it[PostingTable.id] = Uuid.random()
                it[journalEntryId] = id
                it[ledgerAccountId] = line.ledgerAccountId
                it[side] = line.side
                it[amount] = line.amount
                it[sphere] = line.sphere
                it[costCenterId] = line.costCenterId
                it[vatRate] = line.vatRate
                it[vatAmount] = line.vatAmount ?: ZERO_VAT
            }
        }
        write.reversal?.let { link ->
            JournalEntryReversalTable.insert {
                it[reversalEntryId] = id
                it[reversedEntryId] = link.reversedEntryId
                it[reason] = link.reason
                it[createdBy] = write.createdBy
                it[createdAt] = DbClock.nowLocalDateTime()
            }
        }
        AuditLogRecorder.record(
            actorMemberId = write.createdBy,
            actorRole = write.actorRole,
            entityType = AuditEntityType.JOURNAL_ENTRY,
            entityId = id,
            action = AuditAction.CREATE,
            before = null,
            after = Json.encodeToString(JournalEntrySnapshot.serializer(), snapshotOf(write)),
        )
        return id
    }

    private fun snapshotOf(write: JournalEntryWrite) =
        JournalEntrySnapshot(
            entryDate = write.entryDate,
            description = write.description,
            voucherReference = write.voucherReference,
            status = write.status,
            postedAt = write.postedAt,
            createdBy = write.createdBy.toString(),
            donorMemberId = write.donorMemberId?.toString(),
            externalDonorId = write.externalDonorId?.toString(),
            donorCategory = write.donorCategory,
            postings =
                write.postings.map {
                    PostingSnapshot(
                        ledgerAccountId = it.ledgerAccountId.toString(),
                        side = it.side,
                        amount = it.amount,
                        sphere = it.sphere,
                        costCenterId = it.costCenterId?.toString(),
                        vatRate = it.vatRate,
                        vatAmount = it.vatAmount,
                    )
                },
            regionalChapterId = write.regionalChapterId?.toString(),
            origin = write.origin.name,
            reversalOfEntryId = write.reversal?.reversedEntryId?.toString(),
            reversalReason = write.reversal?.reason,
        )

    private fun requireValid(write: JournalEntryWrite) {
        if (write.description.length > JournalEntryBalance.MAX_DESCRIPTION_LENGTH) {
            throw BadRequestException("description must be at most ${JournalEntryBalance.MAX_DESCRIPTION_LENGTH} characters")
        }
        if ((write.voucherReference?.length ?: 0) > JournalEntryBalance.MAX_VOUCHER_REFERENCE_LENGTH) {
            throw BadRequestException("voucherReference must be at most ${JournalEntryBalance.MAX_VOUCHER_REFERENCE_LENGTH} characters")
        }
        val inputs =
            write.postings.map {
                PostingInput(
                    ledgerAccountId = it.ledgerAccountId.toString(),
                    side = it.side,
                    amount = it.amount,
                    sphere = it.sphere,
                )
            }
        if (write.status == JournalEntryStatus.POSTED) {
            // ConflictException, the same class callers already handle for an unbalanced booking.
            val balance = JournalEntryBalance.validateBalanced(inputs)
            if (!balance.balanced) throw ConflictException(balance.reason ?: "Journal entry not balanced")
        }
        val nonPositive = JournalEntryBalance.nonPositiveAmounts(inputs)
        if (nonPositive.isNotEmpty()) throw BadRequestException(JournalEntryBalance.nonPositiveViolationMessage(nonPositive))
        val tooFine = JournalEntryBalance.tooFinelyScaledAmounts(inputs)
        if (tooFine.isNotEmpty()) throw BadRequestException(JournalEntryBalance.scaleViolationMessage(tooFine))
        val tooLarge = JournalEntryBalance.tooLargeAmounts(inputs)
        if (tooLarge.isNotEmpty()) throw BadRequestException(JournalEntryBalance.tooLargeViolationMessage(tooLarge))
    }

    private val ZERO_VAT = BigDecimal("0.00")
}
