package network.lapis.cloud.server.accounting.audit

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MemberTable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.date
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

/** V1.9.400 (V205), hand-written. Read and written only by [CashAuditGrantStore] (and read by the personal data contributor). */
object CashAuditGrantTable : Table("cash_audit_grant") {
    val id: Column<Uuid> = uuid("id")
    val memberId: Column<Uuid> = reference("member_id", MemberTable.id)
    val fiscalYear: Column<Int> = integer("fiscal_year")
    val validFrom: Column<LocalDate> = date("valid_from")
    val validUntil: Column<LocalDate> = date("valid_until")
    val grantedBy: Column<Uuid?> = optReference("granted_by", MemberTable.id)
    val grantedAt: Column<LocalDateTime> = datetime("granted_at")
    val revokedBy: Column<Uuid?> = optReference("revoked_by", MemberTable.id)
    val revokedAt: Column<LocalDateTime?> = datetime("revoked_at").nullable()
    val revokeReason: Column<String?> = varchar("revoke_reason", 200).nullable()
    val signOffVerdict: Column<String?> = varchar("sign_off_verdict", 16).nullable()
    val signOffNote: Column<String?> = varchar("sign_off_note", 4000).nullable()
    val signedOffAt: Column<LocalDateTime?> = datetime("signed_off_at").nullable()
    val version: Column<Int> = integer("version")

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
