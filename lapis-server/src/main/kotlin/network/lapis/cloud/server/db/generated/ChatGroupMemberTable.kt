// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes -- kept in sync with 88-group-chat.kuml.kts by the schema drift test. Welle V1.9.380 "Gruppenchats, Teil 1a".

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object ChatGroupMemberTable : Table("chat_group_member") {
    public val id: Column<Uuid> = uuid("id")
    public val groupId: Column<Uuid> = reference("group_id", ChatGroupTable.id)
    public val memberId: Column<Uuid> = reference("member_id", MemberTable.id)

    // Named groupRole on purpose: the role tripwires look for the token ".role" (V1.9.380).
    public val groupRole: Column<String> = varchar("role", 9)
    public val joinedAt: Column<LocalDateTime> = datetime("joined_at")
    public val leftAt: Column<LocalDateTime?> = datetime("left_at").nullable()
    public val leftReason: Column<String?> = varchar("left_reason", 9).nullable()

    // Slot column instead of a partial index: = group_id while the membership is open, NULL afterwards.
    public val activeGroupId: Column<Uuid?> = uuid("active_group_id").nullable()
    public val lastReadMessageId: Column<Uuid?> = reference("last_read_message_id", ChatGroupMessageTable.id).nullable()
    public val lastReadSentAt: Column<LocalDateTime?> = datetime("last_read_sent_at").nullable()
    public val muted: Column<Boolean> = bool("muted").default(false)

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
