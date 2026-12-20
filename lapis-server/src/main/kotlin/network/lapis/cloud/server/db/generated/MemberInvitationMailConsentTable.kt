// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes (see MemberPublicBioTable.kt) -- kept in sync with 86-invitation-consent.kuml.kts
// by the schema drift test. Welle V1.9.378 "Einwilligung in E-Mail-Einladungen".

package network.lapis.cloud.server.db.generated

import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.date
import org.jetbrains.exposed.v1.datetime.datetime

public object MemberInvitationMailConsentTable : Table("member_invitation_mail_consent") {
    public val id: Column<Uuid> = uuid("id")
    public val memberId: Column<Uuid> = reference("member_id", MemberTable.id)

    // Normalized (trim + lowercase) -- InvitationConsentPolicy.normalize.
    public val address: Column<String> = varchar("address", 254)
    public val evidence: Column<InvitationConsentEvidence> = enumerationByName("evidence", 16)
    public val grantedOn: Column<LocalDate> = date("granted_on")
    public val reference: Column<String?> = varchar("reference", 80).nullable()
    public val recordedAt: Column<LocalDateTime> = datetime("recorded_at")
    public val recordedBy: Column<Uuid> = reference("recorded_by", MemberTable.id)
    public val revokedAt: Column<LocalDateTime?> = datetime("revoked_at").nullable()
    public val revokedBy: Column<Uuid?> = optReference("revoked_by", MemberTable.id)
    public val revocationEvidence: Column<InvitationConsentEvidence?> =
        enumerationByName<InvitationConsentEvidence>("revocation_evidence", 16).nullable()

    // Nullable UNIQUE slot standing in for a partial index: at most one active consent per member.
    public val activeMemberId: Column<Uuid?> = uuid("active_member_id").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
