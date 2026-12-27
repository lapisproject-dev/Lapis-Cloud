// Hand-edited (V1.9.402, V208__written_resolution.sql) after the kuml-codegen-m2m-exposed pattern, see 05-governance.kuml.kts.
package network.lapis.cloud.server.db.generated

import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime

public object WrittenResolutionTable : Table("written_resolution") {
    public val id: Column<Uuid> = uuid("id")
    public val committeeId: Column<Uuid> = reference("committee_id", CommitteeTable.id)
    public val title: Column<String> = varchar("title", 300)
    public val text: Column<String> = varchar("text", 4000)
    public val rule: Column<WrittenResolutionRule> = enumerationByName<WrittenResolutionRule>("rule", 18)
    public val majority: Column<WrittenResolutionMajority?> = enumerationByName<WrittenResolutionMajority>("majority", 14).nullable()
    public val status: Column<WrittenResolutionStatus> = enumerationByName<WrittenResolutionStatus>("status", 12)
    public val notReachedReason: Column<WrittenResolutionNotReachedReason?> = enumerationByName<WrittenResolutionNotReachedReason>("not_reached_reason", 24).nullable()
    public val startedBy: Column<Uuid> = reference("started_by", MemberTable.id)
    public val startedAt: Column<LocalDateTime> = datetime("started_at")
    public val closesAt: Column<LocalDateTime> = datetime("closes_at")
    public val electorateFrozenAt: Column<LocalDateTime> = datetime("electorate_frozen_at")
    public val electorateCount: Column<Int> = integer("electorate_count")
    public val decidedAt: Column<LocalDateTime?> = datetime("decided_at").nullable()
    public val votesYes: Column<Int?> = integer("votes_yes").nullable()
    public val votesNo: Column<Int?> = integer("votes_no").nullable()
    public val votesAbstain: Column<Int?> = integer("votes_abstain").nullable()
    public val votesMissing: Column<Int?> = integer("votes_missing").nullable()
    public val resolutionId: Column<Uuid?> = uuid("resolution_id").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
