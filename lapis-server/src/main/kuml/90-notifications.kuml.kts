// Notification domain -- notice_delivery, member_notification_setting, meeting_rsvp (V200__decision_notifications.sql).
//
// Welle V1.9.396 "Notifications for decisions".
//
// DECISIONS THAT SHAPE THE TABLES -- do not "repair" any of them:
//   * notice_delivery stores NO address: the worker resolves it when it sends. UNIQUE (kind, ref_id, ref_slot, recipient_key) makes a
//     notice happen at most once; the slot is the consensus round or the start of the appointment.
//   * notice_delivery is part of the backup; PENDING rows of a restored bundle become RESTORED (RestoreQueueNeutralization).
//   * Written only by NoticeDeliveryStore / NotificationSettings / MeetingRsvpStore (tripwire tests pin it).
//   * SQL only, V200 (not expressible in the ERM profile): the CHECK constraints.
//
// DSGVO -- member_id is personal data; network.lapis.cloud.server.dsgvo.NotificationPersonalData covers all three tables.
import dev.kuml.profile.erm.ermMappingProfile
import dev.kuml.uml.Multiplicity
import dev.kuml.uml.dsl.applyProfile
import dev.kuml.uml.dsl.stereotype

classDiagram(name = "Notifications") {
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

    val registration =
        classOf(name = "EventRegistration") {
            stereotype("Entity") { "tableName" to "event_registration"; "kotlinObjectName" to "EventRegistrationTable" }
            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
        }

    val delivery =
        classOf(name = "NoticeDelivery") {
            stereotype("Entity") { "tableName" to "notice_delivery"; "kotlinObjectName" to "NoticeDeliveryTable" }
            stereotype("Index") { "columns" to listOf("kind", "ref_id", "ref_slot", "recipient_key"); "unique" to true; "name" to "uq_notice_delivery" }
            stereotype("Index") { "columns" to listOf("status", "next_attempt_at"); "name" to "idx_notice_delivery_due" }
            stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_notice_delivery_member" }
            stereotype("Index") { "columns" to listOf("event_registration_id"); "name" to "idx_notice_delivery_registration" }

            attribute(name = "id", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "id" }
            }
            attribute(name = "kind", type = "String") {
                stereotype("Column") { "columnName" to "kind"; "sqlType" to "VARCHAR(20)" }
            }
            attribute(name = "decisionKind", type = "String") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "decision_kind"; "sqlType" to "VARCHAR(9)" }
            }
            attribute(name = "refId", type = "UUID") {
                stereotype("Column") { "columnName" to "ref_id" }
            }
            attribute(name = "refSlot", type = "String") {
                stereotype("Column") { "columnName" to "ref_slot"; "sqlType" to "VARCHAR(40)" }
            }
            attribute(name = "memberId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "eventRegistrationId", type = "UUID") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "event_registration_id"; "fkEntity" to "EventRegistration" }
            }
            attribute(name = "recipientKey", type = "String") {
                stereotype("Column") { "columnName" to "recipient_key"; "sqlType" to "VARCHAR(48)" }
            }
            attribute(name = "status", type = "String") {
                stereotype("Column") { "columnName" to "status"; "sqlType" to "VARCHAR(11)" }
            }
            attribute(name = "attemptCount", type = "Int") {
                defaultValue = "0"
                stereotype("Column") { "columnName" to "attempt_count" }
            }
            attribute(name = "nextAttemptAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "next_attempt_at" }
            }
            attribute(name = "claimedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "claimed_at" }
            }
            attribute(name = "createdAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "created_at" }
            }
            attribute(name = "finishedAt", type = "LocalDateTime") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "finished_at" }
            }
            attribute(name = "errorClass", type = "String") {
                multiplicity = Multiplicity(0, 1)
                stereotype("Column") { "columnName" to "error_class"; "sqlType" to "VARCHAR(24)" }
            }
        }

    val setting =
        classOf(name = "MemberNotificationSetting") {
            stereotype("Entity") { "tableName" to "member_notification_setting"; "kotlinObjectName" to "MemberNotificationSettingTable" }

            attribute(name = "memberId", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "category", type = "String") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "category"; "sqlType" to "VARCHAR(12)" }
            }
            attribute(name = "channel", type = "String") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "channel"; "sqlType" to "VARCHAR(5)" }
            }
            attribute(name = "enabled", type = "Boolean") {
                stereotype("Column") { "columnName" to "enabled" }
            }
            attribute(name = "updatedAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "updated_at" }
            }
        }

    val rsvp =
        classOf(name = "MeetingRsvp") {
            stereotype("Entity") { "tableName" to "meeting_rsvp"; "kotlinObjectName" to "MeetingRsvpTable" }
            stereotype("Index") { "columns" to listOf("member_id"); "name" to "idx_meeting_rsvp_member" }

            attribute(name = "meetingId", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "meeting_id"; "fkEntity" to "Meeting" }
            }
            attribute(name = "memberId", type = "UUID") {
                stereotype("Id")
                stereotype("Column") { "columnName" to "member_id"; "fkEntity" to "Member" }
            }
            attribute(name = "answer", type = "String") {
                stereotype("Column") { "columnName" to "answer"; "sqlType" to "VARCHAR(5)" }
            }
            attribute(name = "updatedAt", type = "LocalDateTime") {
                stereotype("Column") { "columnName" to "updated_at" }
            }
        }
}
