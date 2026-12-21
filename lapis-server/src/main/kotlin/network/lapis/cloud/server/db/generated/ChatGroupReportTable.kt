// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes -- kept in sync with 88-group-chat.kuml.kts by the schema drift test. Welle V1.9.380 "Gruppenchats, Teil 1a".

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object ChatGroupReportTable : Table("chat_group_report") {
    public val id: Column<Uuid> = uuid("id")
    public val messageId: Column<Uuid> = reference("message_id", ChatGroupMessageTable.id)
    public val reporterId: Column<Uuid> = reference("reporter_id", MemberTable.id)
    public val reason: Column<String> = varchar("reason", 10)

    // Frozen when the report is created: the sender of the message was then OWNER or MODERATOR.
    public val escalatedToBoard: Column<Boolean> = bool("escalated_to_board").default(false)
    public val createdAt: Column<LocalDateTime> = datetime("created_at")
    public val resolvedAt: Column<LocalDateTime?> = datetime("resolved_at").nullable()
    public val resolvedBy: Column<Uuid?> = reference("resolved_by", MemberTable.id).nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
