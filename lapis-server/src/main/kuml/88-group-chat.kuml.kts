// Group chat domain -- chat_group, chat_group_message, chat_group_member, chat_group_invitation and chat_group_report
// (V196__group_chat.sql).
//
// Welle V1.9.380 "Gruppenchats, Teil 1a (Server)". Groups of organization members with the roles OWNER, MODERATOR and MEMBER.
//
// DECISIONS THAT SHAPE THE TABLES -- do not "repair" any of them:
//   * No partial indexes (H2 portability): chat_group_member.active_group_id (= group_id while the membership is open, NULL afterwards)
//     and chat_group_invitation.pending_group_id (= group_id while PENDING) are slot columns; UNIQUE over (slot, member) lets NULLs repeat.
//   * A SYSTEM message stores only the event code (system_event) and the subject member, never a sentence: the client localizes it.
//   * A retracted, hidden or erased TEXT message keeps its row with an empty body (redaction RETRACTED / MODERATED / ERASED).
//   * chat_group_report.escalated_to_board is frozen at report time (the sender was OWNER or MODERATOR then).
//   * All five tables are part of the organization backup (like direct_message). The instance switch organization_settings.group_chat_enabled is
//     forced to FALSE on every restore.
//   * Written only by GroupChatStore (a tripwire test pins it). SQL only, V196: the CHECK constraints.
//   * chat_group_member.role is modelled as "groupRole" in Kotlin (the role tripwires look for the token ".role").
//
// DSGVO -- member references are personal data; network.lapis.cloud.server.dsgvo.GroupChatPersonalData covers all five tables.
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "GroupChat") {
    applyProfile(ermMappingProfile)

    val member =
        classOf(name = "Member") {
            stereotype("Entity") { "tableName" to "member"; "kotlinObjectName" to "MemberTable" }
            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
        }

    val group =
        classOf(name = "ChatGroup") {
            stereotype("Entity") { "tableName" to "chat_group"; "kotlinObjectName" to "ChatGroupTable" }
            stereotype("Index") { "columns" to listOf("dissolved_at"); "name" to "idx_chat_group_dissolved" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "name", type = "String") {
                stereotype("Column") { "columnName" to "name"; "sqlType" to "VARCHAR(100)" }
            }
            attribute(name = "createdBy", type = "UUID") {
                stereotype("Column") { "columnName" to "created_by"; "fkEntity" to "Member" }
            }
            attribute(name = "createdAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "created_at" }
            }
            attribute(name = "dissolvedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "dissolved_at" }
            }
        }

    val message =
        classOf(name = "ChatGroupMessage") {
            stereotype("Entity") { "tableName" to "chat_group_message"; "kotlinObjectName" to "ChatGroupMessageTable" }
            stereotype("Index") { "columns" to listOf("group_id", "sent_at", "id"); "name" to "idx_chat_group_message_page" }
            stereotype("Index") { "columns" to listOf("sender_id"); "name" to "idx_chat_group_message_sender" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "groupId", type = "UUID") {
                stereotype("Column") { "columnName" to "group_id"; "fkEntity" to "ChatGroup" }
            }
            attribute(name = "senderId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "sender_id"; "fkEntity" to "Member" }
            }
            attribute(name = "kind", type = "String") {
                stereotype("Column") { "columnName" to "kind"; "sqlType" to "VARCHAR(6)" }
            }
            attribute(name = "systemEvent", type = "String") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "system_event"; "sqlType" to "VARCHAR(17)" }
            }
            attribute(name = "subjectMemberId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "subject_member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "body", type = "String") {
                stereotype("Column") { "columnName" to "body"; "sqlType" to "VARCHAR(10000)" }
            }
            attribute(name = "sentAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "sent_at" }
            }
            attribute(name = "redactedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "redacted_at" }
            }
            attribute(name = "redaction", type = "String") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "redaction"; "sqlType" to "VARCHAR(9)" }
            }
        }

    val membership =
        classOf(name = "ChatGroupMember") {
            stereotype("Entity") { "tableName" to "chat_group_member"; "kotlinObjectName" to "ChatGroupMemberTable" }
            stereotype("Index") { "columns" to listOf("active_group_id", "member_id"); "unique" to true; "name" to "uq_chat_group_member_active" }
            stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_chat_group_member_member" }
            stereotype("Index") { "columns" to listOf("group_id", "left_at"); "name" to "idx_chat_group_member_group" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "groupId", type = "UUID") {
                stereotype("Column") { "columnName" to "group_id"; "fkEntity" to "ChatGroup" }
            }
            attribute(name = "memberId", type = "UUID") {
                stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "groupRole", type = "String") {
                stereotype("Column") { "columnName" to "role"; "sqlType" to "VARCHAR(9)" }
            }
            attribute(name = "joinedAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "joined_at" }
            }
            attribute(name = "leftAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "left_at" }
            }
            attribute(name = "leftReason", type = "String") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "left_reason"; "sqlType" to "VARCHAR(9)" }
            }
            attribute(name = "activeGroupId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "active_group_id" }
            }
            attribute(name = "lastReadMessageId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "last_read_message_id"; "fkEntity" to "ChatGroupMessage" }
            }
            attribute(name = "lastReadSentAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "last_read_sent_at" }
            }
            attribute(name = "muted", type = "Boolean") {
                defaultValue = "FALSE"
                stereotype("Column") { "columnName" to "muted" }
            }
        }

    val invitation =
        classOf(name = "ChatGroupInvitation") {
            stereotype("Entity") { "tableName" to "chat_group_invitation"; "kotlinObjectName" to "ChatGroupInvitationTable" }
            stereotype("Index") { "columns" to listOf("pending_group_id", "invitee_id"); "unique" to true; "name" to "uq_chat_group_invitation_pending" }
            stereotype("Index") { "columns" to listOf("invitee_id", "status"); "name" to "idx_chat_group_invitation_invitee" }
            stereotype("Index") { "columns" to listOf("group_id"); "name" to "idx_chat_group_invitation_group" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "groupId", type = "UUID") {
                stereotype("Column") { "columnName" to "group_id"; "fkEntity" to "ChatGroup" }
            }
            attribute(name = "inviterId", type = "UUID") {
                stereotype("Column") { "columnName" to "inviter_id"; "fkEntity" to "Member" }
            }
            attribute(name = "inviteeId", type = "UUID") {
                stereotype("Column") { "columnName" to "invitee_id"; "fkEntity" to "Member" }
            }
            attribute(name = "createdAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "created_at" }
            }
            attribute(name = "respondedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "responded_at" }
            }
            attribute(name = "status", type = "String") {
                stereotype("Column") { "columnName" to "status"; "sqlType" to "VARCHAR(9)" }
            }
            attribute(name = "pendingGroupId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "pending_group_id" }
            }
        }

    val report =
        classOf(name = "ChatGroupReport") {
            stereotype("Entity") { "tableName" to "chat_group_report"; "kotlinObjectName" to "ChatGroupReportTable" }
            stereotype("Index") { "columns" to listOf("message_id", "reporter_id"); "unique" to true; "name" to "uq_chat_group_report" }
            stereotype("Index") { "columns" to listOf("escalated_to_board", "resolved_at"); "name" to "idx_chat_group_report_open" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "messageId", type = "UUID") {
                stereotype("Column") { "columnName" to "message_id"; "fkEntity" to "ChatGroupMessage" }
            }
            attribute(name = "reporterId", type = "UUID") {
                stereotype("Column") { "columnName" to "reporter_id"; "fkEntity" to "Member" }
            }
            attribute(name = "reason", type = "String") {
                stereotype("Column") { "columnName" to "reason"; "sqlType" to "VARCHAR(10)" }
            }
            attribute(name = "escalatedToBoard", type = "Boolean") {
                defaultValue = "FALSE"
                stereotype("Column") { "columnName" to "escalated_to_board" }
            }
            attribute(name = "createdAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "created_at" }
            }
            attribute(name = "resolvedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "resolved_at" }
            }
            attribute(name = "resolvedBy", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "resolved_by"; "fkEntity" to "Member" }
            }
        }
}
