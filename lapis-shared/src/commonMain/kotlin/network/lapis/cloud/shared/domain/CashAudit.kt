package network.lapis.cloud.shared.domain

import dev.kilua.rpc.types.Decimal
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/*
 * V1.9.400 -- cash audit ("Kassenpruefung"). The auditor DTOs below are deliberately data-minimised (no acting person, no counterparty, no IBAN, no
 * purpose text, no audit snapshot); `CashAuditDtoFieldAllowlistTest` pins their field names. Add a field only together with that list.
 */

/** A currently usable grant of the signed-in member, carried in the session info (decides only what the client offers). */
@Serializable
data class CashAuditGrantRefDto(
    val grantId: String,
    val fiscalYear: Int,
    val validUntil: LocalDate,
)

@Serializable
enum class CashAuditGrantStatus { ACTIVE, NOT_YET_VALID, EXPIRED, REVOKED }

@Serializable
enum class CashAuditVerdict { NO_OBJECTION, OBJECTIONS }

/** The board's view of a grant. */
@Serializable
data class CashAuditGrantDto(
    val id: String,
    val memberId: String,
    val memberDisplayName: String,
    val fiscalYear: Int,
    val validFrom: LocalDate,
    val validUntil: LocalDate,
    val status: CashAuditGrantStatus,
    val grantedAt: LocalDateTime,
    val revokedAt: LocalDateTime? = null,
    val revokeReason: String? = null,
    val signOffVerdict: CashAuditVerdict? = null,
    val signOffNote: String? = null,
    val signedOffAt: LocalDateTime? = null,
    val version: Int,
)

@Serializable
data class CashAuditGrantInput(
    val memberId: String,
    val fiscalYear: Int,
    val validUntil: LocalDate,
)

@Serializable
data class CashAuditRevokeInput(
    val grantId: String,
    val version: Int,
    val reason: String,
)

/** The auditor's own view of a grant, including expired and revoked ones. */
@Serializable
data class MyCashAuditGrantDto(
    val id: String,
    val fiscalYear: Int,
    val validFrom: LocalDate,
    val validUntil: LocalDate,
    val status: CashAuditGrantStatus,
    val version: Int,
    val signOffVerdict: CashAuditVerdict? = null,
    val signOffNote: String? = null,
    val signedOffAt: LocalDateTime? = null,
)

@Serializable
data class CashAuditSignOffInput(
    val grantId: String,
    val version: Int,
    val verdict: CashAuditVerdict,
    val note: String,
)

@Serializable
data class CashAuditJournalQuery(
    val afterDate: LocalDate? = null,
    val afterId: String? = null,
    val limit: Int = 100,
)

@Serializable
data class CashAuditPostingDto(
    val accountNumber: String,
    val accountName: String,
    val side: PostingSide,
    val amount: Decimal,
    val sphere: GemeinnuetzigkeitSphere?,
    val costCenterName: String? = null,
)

@Serializable
data class CashAuditJournalEntryDto(
    val id: String,
    val entryDate: LocalDate,
    val description: String,
    val voucherReference: String? = null,
    val reversedByEntryId: String? = null,
    val reversalOfEntryId: String? = null,
    val postings: List<CashAuditPostingDto>,
)

@Serializable
data class CashAuditJournalPageDto(
    val entries: List<CashAuditJournalEntryDto>,
    val nextAfterDate: LocalDate? = null,
    val nextAfterId: String? = null,
)

@Serializable
data class CashAuditAccountDto(
    val accountNumber: String,
    val name: String,
    val type: LedgerAccountType,
    val active: Boolean,
    val openingBalance: Decimal,
    val closingBalance: Decimal,
    val debitTotal: Decimal,
    val creditTotal: Decimal,
)

@Serializable
data class CashAuditCostCenterDto(
    val code: String,
    val name: String,
    val debitTotal: Decimal,
    val creditTotal: Decimal,
)

@Serializable
data class CashAuditPageQuery(
    val afterDate: LocalDate? = null,
    val afterId: String? = null,
    val limit: Int = 100,
)

@Serializable
data class CashAuditBankLineDto(
    val id: String,
    val bookingDate: LocalDate,
    val bankAccountLabel: String,
    val amount: Decimal,
    val assigned: Boolean,
    val voucherReference: String? = null,
)

@Serializable
data class CashAuditBankLinePageDto(
    val lines: List<CashAuditBankLineDto>,
    val nextAfterDate: LocalDate? = null,
    val nextAfterId: String? = null,
)

@Serializable
data class CashAuditOpenItemDto(
    val id: String,
    val documentDate: LocalDate,
    val dueDate: LocalDate,
    val amount: Decimal,
    val remainingAmount: Decimal,
    val status: OpenItemStatus,
    val voucherReference: String? = null,
    /** Only set when the counterparty name literally stands in the booking text of the linked entry. */
    val counterpartyLabel: String? = null,
)

@Serializable
data class CashAuditOpenItemPageDto(
    val items: List<CashAuditOpenItemDto>,
    val nextAfterDate: LocalDate? = null,
    val nextAfterId: String? = null,
)

@Serializable
data class CashAuditLogQuery(
    val beforeSequenceNumber: Long? = null,
    val limit: Int = 100,
)

@Serializable
data class CashAuditLogEntryDto(
    val sequenceNumber: Long,
    val occurredAt: LocalDateTime,
    val entityType: AuditEntityType,
    val action: AuditAction,
    val reference: String,
)

@Serializable
enum class CashAuditChainOutcome { OK, BROKEN, IN_PROGRESS }

/** No sequence numbers and no content: only how far the check got and what it found. */
@Serializable
data class CashAuditChainWindowDto(
    val checked: Int,
    val total: Int,
    val nextCursor: Long? = null,
    val outcome: CashAuditChainOutcome,
)
