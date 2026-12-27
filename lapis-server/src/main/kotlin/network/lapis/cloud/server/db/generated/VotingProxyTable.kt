// Hand-edited (V1.9.402, V207__voting_proxy.sql) after the kuml-codegen-m2m-exposed pattern, see 05-governance.kuml.kts.
package network.lapis.cloud.server.db.generated

import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.VotingProxyChannel
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime

public object VotingProxyTable : Table("voting_proxy") {
    public val id: Column<Uuid> = uuid("id")
    public val meetingId: Column<Uuid> = reference("meeting_id", MeetingTable.id)
    public val grantorMemberId: Column<Uuid> = reference("grantor_member_id", MemberTable.id)
    public val holderMemberId: Column<Uuid> = reference("holder_member_id", MemberTable.id)
    public val status: Column<VotingProxyStatus> = enumerationByName<VotingProxyStatus>("status", 12)
    public val statusReason: Column<VotingProxyStatusReason?> = enumerationByName<VotingProxyStatusReason>("status_reason", 32).nullable()
    public val channel: Column<VotingProxyChannel> = enumerationByName<VotingProxyChannel>("channel", 6)
    public val declaredAt: Column<LocalDateTime> = datetime("declared_at")
    public val paperPresentedAt: Column<LocalDateTime?> = datetime("paper_presented_at").nullable()
    public val recordedBy: Column<Uuid?> = optReference("recorded_by", MemberTable.id)
    public val statusChangedAt: Column<LocalDateTime> = datetime("status_changed_at")
    public val statusChangedBy: Column<Uuid?> = optReference("status_changed_by", MemberTable.id)
    public val openGrantorKey: Column<Uuid?> = uuid("open_grantor_key").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
