// Hand-written, mirroring the generated-file convention of db/generated -- kept in sync with 90-notifications.kuml.kts by the schema drift
// test. Welle V1.9.396 (V200).

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object MeetingRsvpTable : Table("meeting_rsvp") {
    public val meetingId: Column<Uuid> = reference("meeting_id", MeetingTable.id)
    public val memberId: Column<Uuid> = reference("member_id", MemberTable.id)
    public val answer: Column<String> = varchar("answer", 5)
    public val updatedAt: Column<LocalDateTime> = datetime("updated_at")

    override val primaryKey: PrimaryKey = PrimaryKey(meetingId, memberId)
}
