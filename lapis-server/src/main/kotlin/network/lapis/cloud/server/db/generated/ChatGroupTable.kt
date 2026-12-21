// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes -- kept in sync with 88-group-chat.kuml.kts by the schema drift test. Welle V1.9.380 "Gruppenchats, Teil 1a".

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object ChatGroupTable : Table("chat_group") {
    public val id: Column<Uuid> = uuid("id")
    public val name: Column<String> = varchar("name", 100)
    public val createdBy: Column<Uuid> = reference("created_by", MemberTable.id)
    public val createdAt: Column<LocalDateTime> = datetime("created_at")
    public val dissolvedAt: Column<LocalDateTime?> = datetime("dissolved_at").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
