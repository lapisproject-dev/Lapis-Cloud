// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes -- kept in sync with 88-group-chat.kuml.kts by the schema drift test. Welle V1.9.380 "Gruppenchats, Teil 1a".

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object ChatGroupInvitationTable : Table("chat_group_invitation") {
    public val id: Column<Uuid> = uuid("id")
    public val groupId: Column<Uuid> = reference("group_id", ChatGroupTable.id)
    public val inviterId: Column<Uuid> = reference("inviter_id", MemberTable.id)
    public val inviteeId: Column<Uuid> = reference("invitee_id", MemberTable.id)
    public val createdAt: Column<LocalDateTime> = datetime("created_at")
    public val respondedAt: Column<LocalDateTime?> = datetime("responded_at").nullable()
    public val status: Column<String> = varchar("status", 9)

    // Slot column instead of a partial index: = group_id while PENDING, NULL afterwards.
    public val pendingGroupId: Column<Uuid?> = uuid("pending_group_id").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
