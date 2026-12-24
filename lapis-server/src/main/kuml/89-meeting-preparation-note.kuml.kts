// Meeting preparation note domain -- meeting_preparation_note (V198__meeting_preparation_note.sql).
//
// Welle V1.9.387 "Vorbereitungsnotizen". A private note of the chair or the minute taker of a Sitzung, one per agenda item.
//
// DECISIONS THAT SHAPE THE TABLE -- do not "repair" any of them:
//   * Readable and writable ONLY by the Sitzung's chair and minute taker (strict id comparison with meeting.chair_member_id and
//     meeting.minute_taker_member_id). Not by an administrator, the board, the recording office of the committee, a deputy or a participant.
//     MeetingSessionAccess.roleOf is deliberately NOT used: it grants LEAD to BOARD/ADMIN/recording office.
//   * No audit entry and no log line with text or length: even an administrator must not learn that a note exists.
//   * No ON DELETE CASCADE (project convention): the two places that delete an agenda item call MeetingPreparationNoteStore.deleteAllForItemInTx.
//   * Part of the organization backup (not in EXCLUDED_TABLES; the ADMIN-only backup file is a read path, documented in the architecture doc).
//   * DSGVO: MeetingPreparationNotePersonalData exports metadata only (no text) and anonymizes last_author_member_id on erasure.
//   * Written only by MeetingPreparationNoteStore (a tripwire test pins it). A row never holds an empty body (CHECK in V198); saving an empty
//     text deletes the row. meeting_id always equals agenda_item.meeting_id (checked in code).
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "MeetingPreparationNote") {
    applyProfile(ermMappingProfile)

    val member =
        classOf(name = "Member") {
            stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
        }

    val meeting =
        classOf(name = "Meeting") {
            stereotype("Entity") { "tableName" to "meeting"; "kotlinObjectName" to "MeetingTable" }
            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
        }

    val agendaItem =
        classOf(name = "AgendaItem") {
            stereotype("Entity") { "tableName" to "agenda_item"; "kotlinObjectName" to "AgendaItemTable" }
            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
        }

    val note =
        classOf(name = "MeetingPreparationNote") {
            stereotype("Entity") { "tableName" to "meeting_preparation_note"; "kotlinObjectName" to "MeetingPreparationNoteTable" }
            stereotype("Index") { "columns" to listOf("agenda_item_id"); "unique" to true; "name" to "uq_meeting_preparation_note_item" }
            stereotype("Index") { "columns" to listOf("meeting_id"); "name" to "idx_meeting_preparation_note_meeting" }
            stereotype("Index") { "columns" to listOf("last_author_member_id"); "name" to "idx_meeting_preparation_note_author" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "meetingId", type = "UUID") {
                stereotype("Column") { "columnName" to "meeting_id"; "fkEntity" to "Meeting" }
            }
            attribute(name = "agendaItemId", type = "UUID") {
                stereotype("Column") { "columnName" to "agenda_item_id"; "fkEntity" to "AgendaItem" }
            }
            attribute(name = "body", type = "String") {
                stereotype("Column") { "columnName" to "body"; "sqlType" to "VARCHAR(8000)" }
            }
            attribute(name = "version", type = "Long") {
                stereotype("Column") { "columnName" to "version" }
            }
            attribute(name = "lastAuthorMemberId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "last_author_member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "createdAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "created_at" }
            }
            attribute(name = "updatedAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "updated_at" }
            }
        }
}
