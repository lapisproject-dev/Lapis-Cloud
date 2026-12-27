package network.lapis.cloud.server.accounting.audit

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.CashAuditVerdict
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val MAX_LISTED = 500

/**
 * V1.9.400 -- the ONLY writer (and, besides the DSGVO contributor, the only reader) of `cash_audit_grant` (pinned by
 * `CashAuditTripwireTest`). Every function runs inside the caller's transaction. [insertGrantLocked] expects the caller to hold the
 * target member's row lock (the "one valid grant per member and year" rule depends on time and cannot be a constraint).
 */
internal object CashAuditGrantStore {
    fun insertGrantLocked(
        memberId: Uuid,
        fiscalYear: Int,
        validFrom: LocalDate,
        validUntil: LocalDate,
        grantedBy: Uuid,
        now: LocalDateTime,
    ): Uuid {
        val newId = Uuid.random()
        CashAuditGrantTable.insert {
            it[id] = newId
            it[CashAuditGrantTable.memberId] = memberId
            it[CashAuditGrantTable.fiscalYear] = fiscalYear
            it[CashAuditGrantTable.validFrom] = validFrom
            it[CashAuditGrantTable.validUntil] = validUntil
            it[CashAuditGrantTable.grantedBy] = grantedBy
            it[grantedAt] = now
            it[version] = 0
        }
        return newId
    }

    /** Compare-and-set on the version and `revoked_at IS NULL`. */
    fun revokeLocked(
        grantId: Uuid,
        expectedVersion: Int,
        revokedBy: Uuid,
        reason: String,
        now: LocalDateTime,
    ): Boolean =
        CashAuditGrantTable.update({
            (CashAuditGrantTable.id eq grantId) and (CashAuditGrantTable.version eq expectedVersion) and
                CashAuditGrantTable.revokedAt.isNull()
        }) {
            it[CashAuditGrantTable.revokedBy] = revokedBy
            it[revokedAt] = now
            it[revokeReason] = reason
            it[version] = expectedVersion + 1
        } == 1

    /** Compare-and-set on the version and `signed_off_at IS NULL` (and not revoked). */
    fun signOffLocked(
        grantId: Uuid,
        expectedVersion: Int,
        verdict: CashAuditVerdict,
        note: String,
        now: LocalDateTime,
    ): Boolean =
        CashAuditGrantTable.update({
            (CashAuditGrantTable.id eq grantId) and (CashAuditGrantTable.version eq expectedVersion) and
                CashAuditGrantTable.signedOffAt.isNull() and CashAuditGrantTable.revokedAt.isNull()
        }) {
            it[signOffVerdict] = verdict.name
            it[signOffNote] = note
            it[signedOffAt] = now
            it[version] = expectedVersion + 1
        } == 1

    fun byId(grantId: Uuid): ResultRow? = CashAuditGrantTable.selectAll().where { CashAuditGrantTable.id eq grantId }.singleOrNull()

    fun ofMember(memberId: Uuid): List<ResultRow> =
        CashAuditGrantTable
            .selectAll()
            .where { CashAuditGrantTable.memberId eq memberId }
            .orderBy(CashAuditGrantTable.fiscalYear to SortOrder.DESC, CashAuditGrantTable.grantedAt to SortOrder.DESC)
            .limit(MAX_LISTED)
            .toList()

    fun ofMemberAndYear(
        memberId: Uuid,
        fiscalYear: Int,
    ): List<ResultRow> =
        CashAuditGrantTable
            .selectAll()
            .where { (CashAuditGrantTable.memberId eq memberId) and (CashAuditGrantTable.fiscalYear eq fiscalYear) }
            .toList()

    fun all(): List<ResultRow> =
        CashAuditGrantTable
            .selectAll()
            .orderBy(CashAuditGrantTable.grantedAt to SortOrder.DESC, CashAuditGrantTable.id to SortOrder.DESC)
            .limit(MAX_LISTED)
            .toList()
}
