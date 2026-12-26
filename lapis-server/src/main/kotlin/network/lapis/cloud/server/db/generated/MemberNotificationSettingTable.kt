// Hand-written, mirroring the generated-file convention of db/generated -- kept in sync with 90-notifications.kuml.kts by the schema drift
// test. Welle V1.9.396 (V200).

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object MemberNotificationSettingTable : Table("member_notification_setting") {
    public val memberId: Column<Uuid> = reference("member_id", MemberTable.id)
    public val category: Column<String> = varchar("category", 12)
    public val channel: Column<String> = varchar("channel", 5)
    public val enabled: Column<Boolean> = bool("enabled")
    public val updatedAt: Column<LocalDateTime> = datetime("updated_at")

    override val primaryKey: PrimaryKey = PrimaryKey(memberId, category, channel)
}
