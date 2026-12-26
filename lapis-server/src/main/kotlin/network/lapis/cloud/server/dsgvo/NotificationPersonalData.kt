package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.db.generated.MeetingRsvpTable
import network.lapis.cloud.server.db.generated.MemberNotificationSettingTable
import network.lapis.cloud.server.db.generated.NoticeDeliveryTable
import network.lapis.cloud.server.notice.MeetingRsvpStore
import network.lapis.cloud.server.notice.NoticeDeliveryStore
import network.lapis.cloud.server.notice.NotificationSettings
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.396 -- the member's notice ledger (kind, status, times; no reference and no title), the own notification switches and the own answers
 * to meetings. No retention duty: deleted in every [ErasureMode]. The export for a third party carries counts only.
 */
object NotificationPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "notifications"
    override val displayName = "Benachrichtigungen"
    override val coveredTables = setOf(NoticeDeliveryTable, MemberNotificationSettingTable, MeetingRsvpTable)

    override fun exportMember(memberId: Uuid) =
        buildJsonObject {
            put(
                "notices",
                buildJsonArray {
                    NoticeDeliveryTable
                        .selectAll()
                        .where { NoticeDeliveryTable.memberId eq memberId }
                        .forEach { row ->
                            add(
                                buildJsonObject {
                                    put("kind", row[NoticeDeliveryTable.kind])
                                    put("status", row[NoticeDeliveryTable.status])
                                    put("createdAt", row[NoticeDeliveryTable.createdAt].toString())
                                    put("finishedAt", row[NoticeDeliveryTable.finishedAt]?.toString())
                                },
                            )
                        }
                },
            )
            put(
                "settings",
                buildJsonArray {
                    MemberNotificationSettingTable
                        .selectAll()
                        .where { MemberNotificationSettingTable.memberId eq memberId }
                        .forEach { row ->
                            add(
                                buildJsonObject {
                                    put("category", row[MemberNotificationSettingTable.category])
                                    put("channel", row[MemberNotificationSettingTable.channel])
                                    put("enabled", row[MemberNotificationSettingTable.enabled])
                                    put("updatedAt", row[MemberNotificationSettingTable.updatedAt].toString())
                                },
                            )
                        }
                },
            )
            put(
                "meetingAnswers",
                buildJsonArray {
                    MeetingRsvpTable
                        .selectAll()
                        .where { MeetingRsvpTable.memberId eq memberId }
                        .forEach { row ->
                            add(
                                buildJsonObject {
                                    put("meetingId", row[MeetingRsvpTable.meetingId].toString())
                                    put("answer", row[MeetingRsvpTable.answer])
                                    put("updatedAt", row[MeetingRsvpTable.updatedAt].toString())
                                },
                            )
                        }
                },
            )
        }

    override fun exportMemberForThirdParty(memberId: Uuid) =
        buildJsonObject {
            put("contentWithheld", true)
            put("noticeCount", NoticeDeliveryTable.selectAll().where { NoticeDeliveryTable.memberId eq memberId }.count())
            put(
                "settingCount",
                MemberNotificationSettingTable.selectAll().where { MemberNotificationSettingTable.memberId eq memberId }.count(),
            )
            put("meetingAnswerCount", MeetingRsvpTable.selectAll().where { MeetingRsvpTable.memberId eq memberId }.count())
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> =
        listOf(
            TableErasureOutcome(table = "notice_delivery", rowsDeleted = NoticeDeliveryStore.deleteForMemberInTx(memberId)),
            TableErasureOutcome(table = "member_notification_setting", rowsDeleted = NotificationSettings.deleteForMemberInTx(memberId)),
            TableErasureOutcome(table = "meeting_rsvp", rowsDeleted = MeetingRsvpStore.deleteForMemberInTx(memberId)),
        )
}
