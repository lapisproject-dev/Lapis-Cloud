package network.lapis.cloud.server.accounting.audit

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.activeChapterTreasurerIds
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CashAuditGrantRefDto
import network.lapis.cloud.shared.domain.CashAuditGrantStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.rpc.CashAuditGrantUnavailableException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import kotlin.uuid.Uuid

/** What an active grant allows: reading one fiscal (calendar) year. */
internal data class CashAuditScope(
    val grantId: Uuid,
    val fiscalYear: Int,
) {
    val from: LocalDate get() = LocalDate(fiscalYear, 1, 1)
    val through: LocalDate get() = LocalDate(fiscalYear, 12, 31)

    fun contains(date: LocalDate): Boolean = date >= from && date <= through
}

/**
 * V1.9.400 -- the ONE place that turns a grant into rights. Read fresh on every call inside the transaction of the query (no cache), so a
 * revoke or an expiry is effective on the very next call. The auditor stays an ordinary MEMBER; no other service changes its gate.
 */
internal object CashAuditAccess {
    fun statusOf(
        row: ResultRow,
        today: LocalDate,
    ): CashAuditGrantStatus =
        when {
            row[CashAuditGrantTable.revokedAt] != null -> CashAuditGrantStatus.REVOKED
            today < row[CashAuditGrantTable.validFrom] -> CashAuditGrantStatus.NOT_YET_VALID
            today > row[CashAuditGrantTable.validUntil] -> CashAuditGrantStatus.EXPIRED
            else -> CashAuditGrantStatus.ACTIVE
        }

    /** A plain organisation member without any office, not even a chapter treasurer grant. */
    fun isEligible(current: CurrentMember): Boolean =
        current.role == AccountRole.MEMBER &&
            !current.isAdmin &&
            current.status in MemberStatusSets.ORGANIZATION_MEMBER &&
            current.activeChapterTreasurerIds().isEmpty()

    /** For the dashboard: the member's active grants without an audit note yet. Inside the caller's transaction. */
    fun openSignOffs(
        memberId: Uuid,
        today: LocalDate,
    ): List<CashAuditGrantRefDto> =
        CashAuditGrantStore
            .ofMember(memberId)
            .filter { statusOf(row = it, today = today) == CashAuditGrantStatus.ACTIVE && it[CashAuditGrantTable.signedOffAt] == null }
            .map { toRef(it) }

    private fun toRef(row: ResultRow) =
        CashAuditGrantRefDto(
            grantId = row[CashAuditGrantTable.id].toString(),
            fiscalYear = row[CashAuditGrantTable.fiscalYear],
            validUntil = row[CashAuditGrantTable.validUntil],
        )

    /** The caller's currently usable grants (empty for anyone not eligible). Inside the caller's transaction. */
    fun activeGrantRefs(current: CurrentMember): List<CashAuditGrantRefDto> {
        check(TransactionManager.currentOrNull() != null) { "activeGrantRefs must be called inside an open transaction {} block" }
        if (!isEligible(current)) return emptyList()
        val today = OrganizationTimeZone.today()
        return CashAuditGrantStore
            .ofMember(current.memberId)
            .filter { statusOf(row = it, today = today) == CashAuditGrantStatus.ACTIVE }
            .map { toRef(it) }
    }
}

/**
 * The gate of every auditor call; the only caller is `CashAuditService`. A foreign or unknown id answers [NotFoundException] (no existence
 * oracle); only the caller's OWN grant tells why it cannot be used.
 */
internal fun CurrentMember.requireActiveCashAuditGrant(grantId: Uuid): CashAuditScope {
    check(TransactionManager.currentOrNull() != null) { "requireActiveCashAuditGrant must be called inside an open transaction {} block" }
    val row =
        CashAuditGrantStore.byId(grantId)?.takeIf { it[CashAuditGrantTable.memberId] == memberId }
            ?: throw NotFoundException("Cash audit grant not found")
    when (CashAuditAccess.statusOf(row = row, today = OrganizationTimeZone.today())) {
        CashAuditGrantStatus.REVOKED -> throw CashAuditGrantUnavailableException(reason = "REVOKED")
        CashAuditGrantStatus.EXPIRED -> throw CashAuditGrantUnavailableException(reason = "EXPIRED")
        CashAuditGrantStatus.NOT_YET_VALID -> throw CashAuditGrantUnavailableException(reason = "NOT_YET_VALID")
        CashAuditGrantStatus.ACTIVE -> Unit
    }
    if (!CashAuditAccess.isEligible(this)) throw CashAuditGrantUnavailableException(reason = "NO_LONGER_ELIGIBLE")
    return CashAuditScope(grantId = grantId, fiscalYear = row[CashAuditGrantTable.fiscalYear])
}
