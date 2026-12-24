// Welle V1.9.387 "Vorbereitungsnotizen" -- hand-edited, see 89-meeting-preparation-note.kuml.kts and V198__meeting_preparation_note.sql.

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object MeetingPreparationNoteTable : Table("meeting_preparation_note") {
    public val id: Column<Uuid> = uuid("id")
    public val meetingId: Column<Uuid> = reference("meeting_id", MeetingTable.id)
    public val agendaItemId: Column<Uuid> = reference("agenda_item_id", AgendaItemTable.id)
    public val body: Column<String> = varchar("body", 8000)
    public val version: Column<Long> = long("version")
    public val lastAuthorMemberId: Column<Uuid?> = optReference("last_author_member_id", MemberTable.id)
    public val createdAt: Column<LocalDateTime> = datetime("created_at")
    public val updatedAt: Column<LocalDateTime> = datetime("updated_at")

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
