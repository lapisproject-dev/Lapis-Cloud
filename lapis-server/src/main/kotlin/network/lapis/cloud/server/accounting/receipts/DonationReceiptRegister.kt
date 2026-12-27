package network.lapis.cloud.server.accounting.receipts

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.DonationReceiptKind
import network.lapis.cloud.shared.domain.DonationReceiptStatusDto
import network.lapis.cloud.shared.rpc.DonationAlreadyCollectivelyCertifiedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

private const val CHUNK = 1_000

internal data class RegisterRow(
    val kind: DonationReceiptKind,
    val collectiveReceiptId: Uuid?,
    val issuedAt: LocalDateTime,
)

internal enum class SingleRegistration { NEW, ALREADY_SINGLE }

/**
 * V1.9.400 -- the ONLY writer of `donation_receipt_register` (pinned by `CashAuditTripwireTest`). Every writer must hold the row lock of
 * the journal entry (`forNonKeyUpdate()`): that lock, not the unique constraint, is what serialises a receipt with a reversal and with a
 * parallel receipt. Inside the caller's transaction.
 */
internal object DonationReceiptRegister {
    fun statusOf(entryIds: Collection<Uuid>): Map<Uuid, RegisterRow> =
        entryIds
            .distinct()
            .chunked(CHUNK)
            .flatMap { chunk ->
                DonationReceiptRegisterTable
                    .selectAll()
                    .where { DonationReceiptRegisterTable.journalEntryId inList chunk }
                    .map {
                        it[DonationReceiptRegisterTable.journalEntryId] to
                            RegisterRow(
                                kind = DonationReceiptKind.valueOf(it[DonationReceiptRegisterTable.kind]),
                                collectiveReceiptId = it[DonationReceiptRegisterTable.collectiveReceiptId],
                                issuedAt = it[DonationReceiptRegisterTable.issuedAt],
                            )
                    }
            }.toMap()

    fun isCertified(entryId: Uuid): Boolean =
        DonationReceiptRegisterTable
            .selectAll()
            .where { DonationReceiptRegisterTable.journalEntryId eq entryId }
            .limit(1)
            .count() > 0

    /** Idempotent for a second individual download; refuses an entry that already belongs to a collective receipt. */
    fun registerSingleLocked(
        entryId: Uuid,
        issuedBy: Uuid,
        now: LocalDateTime,
    ): SingleRegistration {
        val existing = statusOf(listOf(entryId))[entryId]
        if (existing != null) {
            if (existing.kind == DonationReceiptKind.COLLECTIVE) {
                throw DonationAlreadyCollectivelyCertifiedException(
                    date = OrganizationTimeZone.dateOf(existing.issuedAt).toString(),
                    collectiveReceiptId = existing.collectiveReceiptId.toString(),
                )
            }
            return SingleRegistration.ALREADY_SINGLE
        }
        insert(entryId = entryId, kind = DonationReceiptKind.SINGLE, collectiveReceiptId = null, issuedBy = issuedBy, now = now)
        return SingleRegistration.NEW
    }

    /** The caller has checked under the journal row locks that none of [entryIds] is registered. */
    fun registerCollectiveLocked(
        entryIds: Collection<Uuid>,
        collectiveReceiptId: Uuid,
        issuedBy: Uuid?,
        now: LocalDateTime,
    ) {
        entryIds.forEach {
            insert(
                entryId = it,
                kind = DonationReceiptKind.COLLECTIVE,
                collectiveReceiptId = collectiveReceiptId,
                issuedBy = issuedBy,
                now = now,
            )
        }
    }

    fun toDto(
        row: RegisterRow,
        collectiveYear: Int?,
    ): DonationReceiptStatusDto =
        DonationReceiptStatusDto(
            kind = row.kind,
            date = OrganizationTimeZone.dateOf(row.issuedAt),
            collectiveReceiptYear = collectiveYear,
        )

    private fun insert(
        entryId: Uuid,
        kind: DonationReceiptKind,
        collectiveReceiptId: Uuid?,
        issuedBy: Uuid?,
        now: LocalDateTime,
    ) {
        DonationReceiptRegisterTable.insert {
            it[id] = Uuid.random()
            it[journalEntryId] = entryId
            it[DonationReceiptRegisterTable.kind] = kind.name
            it[DonationReceiptRegisterTable.collectiveReceiptId] = collectiveReceiptId
            it[issuedAt] = now
            it[DonationReceiptRegisterTable.issuedBy] = issuedBy
        }
    }
}
