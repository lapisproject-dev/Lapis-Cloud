// Hand-edited (V1.9.402, V208__written_resolution.sql) after the kuml-codegen-m2m-exposed pattern, see 05-governance.kuml.kts.
package network.lapis.cloud.server.db.generated

import kotlin.uuid.Uuid
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table

public object WrittenResolutionEligibleVoterTable : Table("written_resolution_eligible_voter") {
    public val id: Column<Uuid> = uuid("id")
    public val writtenResolutionId: Column<Uuid> = reference("written_resolution_id", WrittenResolutionTable.id)
    public val memberId: Column<Uuid> = reference("member_id", MemberTable.id)

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
