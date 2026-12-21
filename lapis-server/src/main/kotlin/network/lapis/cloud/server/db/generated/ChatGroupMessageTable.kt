// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes -- kept in sync with 88-group-chat.kuml.kts by the schema drift test. Welle V1.9.380 "Gruppenchats, Teil 1a".

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object ChatGroupMessageTable : Table("chat_group_message") {
    public val id: Column<Uuid> = uuid("id")
    public val groupId: Column<Uuid> = reference("group_id", ChatGroupTable.id)

    // NULL only for a SYSTEM message.
    public val senderId: Column<Uuid?> = reference("sender_id", MemberTable.id).nullable()
    public val kind: Column<String> = varchar("kind", 6)
    public val systemEvent: Column<String?> = varchar("system_event", 17).nullable()
    public val subjectMemberId: Column<Uuid?> = reference("subject_member_id", MemberTable.id).nullable()

    // Empty for a SYSTEM message and after a retraction, hiding or erasure.
    public val body: Column<String> = varchar("body", 10000)
    public val sentAt: Column<LocalDateTime> = datetime("sent_at")
    public val redactedAt: Column<LocalDateTime?> = datetime("redacted_at").nullable()
    public val redaction: Column<String?> = varchar("redaction", 9).nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
