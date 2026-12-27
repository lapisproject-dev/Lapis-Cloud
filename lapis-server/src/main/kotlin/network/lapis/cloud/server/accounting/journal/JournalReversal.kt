package network.lapis.cloud.server.accounting.journal

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.accounting.receipts.DonationReceiptRegister
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forNonKeyUpdate
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.PostingTable
import network.lapis.cloud.server.rpc.JournalEntryBalance
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.JournalEntryStatus
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.rpc.CertifiedDonationReversalException
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** V1.9.399: the mirrored entry of a reversal, built from the ORIGINAL rows. Writes nothing and never touches the original. */
internal object JournalReversal {
    /**
     * Every posting with swapped side, the same account, amount, sphere, cost center and frozen VAT values; the same donor fields and
     * regional chapter. Runs inside the caller's transaction.
     */
    fun mirror(
        originalId: Uuid,
        on: LocalDate,
        description: String,
        reason: String?,
        actor: Uuid,
        role: AccountRole,
        voucherReference: String? = null,
    ): JournalEntryWrite {
        // V1.9.400: the row lock serialises a reversal with the donation receipts (which lock the same row); every reversal goes through here.
        val original =
            JournalEntryTable
                .selectAll()
                .where { JournalEntryTable.id eq originalId }
                .forNonKeyUpdate()
                .singleOrNull()
                ?: throw ConflictException("JournalEntry $originalId does not exist")
        if (DonationReceiptRegister.isCertified(originalId)) throw CertifiedDonationReversalException()
        val postings = PostingTable.selectAll().where { PostingTable.journalEntryId eq originalId }.toList()
        if (postings.isEmpty()) throw ConflictException("JournalEntry $originalId has no postings")
        val voucher =
            voucherReference
                ?: "STORNO-${original[JournalEntryTable.voucherReference] ?: originalId.toString()}"
                    .take(JournalEntryBalance.MAX_VOUCHER_REFERENCE_LENGTH)
        return JournalEntryWrite(
            entryDate = on,
            description = description.take(JournalEntryBalance.MAX_DESCRIPTION_LENGTH),
            voucherReference = voucher,
            createdBy = actor,
            actorRole = role,
            status = JournalEntryStatus.POSTED,
            postedAt = DbClock.nowLocalDateTime(),
            origin = JournalOrigin.REVERSAL,
            postings =
                postings.map { row ->
                    PostingWrite(
                        ledgerAccountId = row[PostingTable.ledgerAccountId],
                        side = if (row[PostingTable.side] == PostingSide.DEBIT) PostingSide.CREDIT else PostingSide.DEBIT,
                        amount = row[PostingTable.amount],
                        sphere = row[PostingTable.sphere],
                        costCenterId = row[PostingTable.costCenterId],
                        vatRate = row[PostingTable.vatRate],
                        vatAmount = row[PostingTable.vatAmount],
                    )
                },
            donorMemberId = original[JournalEntryTable.donorMemberId],
            externalDonorId = original[JournalEntryTable.externalDonorId],
            donorCategory = original[JournalEntryTable.donorCategory],
            regionalChapterId = original[JournalEntryTable.regionalChapterId],
            reversal = ReversalLink(reversedEntryId = originalId, reason = reason),
        )
    }
}
