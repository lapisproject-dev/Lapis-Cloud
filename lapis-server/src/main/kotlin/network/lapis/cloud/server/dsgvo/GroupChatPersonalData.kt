package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.ChatGroupInvitationTable
import network.lapis.cloud.server.db.generated.ChatGroupMemberTable
import network.lapis.cloud.server.db.generated.ChatGroupMessageTable
import network.lapis.cloud.server.db.generated.ChatGroupReportTable
import network.lapis.cloud.server.db.generated.ChatGroupTable
import network.lapis.cloud.server.groupchat.GroupChatMembership
import network.lapis.cloud.server.groupchat.GroupChatStore
import network.lapis.cloud.server.groupchat.LEFT_ERASED
import network.lapis.cloud.server.messaging.MessagingEventTrigger
import network.lapis.cloud.shared.domain.ErasureMode
import kotlin.uuid.Uuid

/**
 * V1.9.380 -- what the group chats hold about a member (the five tables `chat_group`, `chat_group_member`, `chat_group_invitation`,
 * `chat_group_message`, `chat_group_report`; every read and write goes through [GroupChatStore]).
 *
 * **Export (Art. 15):** the member's memberships, own TEXT messages, own reports, invitations sent or received, and the groups created. NEVER the
 * messages of other people and no name of another person.
 *
 * **Erasure, [ErasureMode.ANONYMIZE]:** every open membership is left (reason `ERASED`, including the hand-over of the ownership or the
 * dissolution of the group), pending invitations the member sent or received are withdrawn, the reports the member filed are deleted. The
 * member's messages STAY (the other members' conversation history), like the direct messages. **[ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED]:**
 * additionally every own TEXT message is emptied (`redaction = ERASED`).
 */
object GroupChatPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "groupChats"
    override val displayName = "Gruppenchats"
    override val coveredTables =
        setOf(ChatGroupTable, ChatGroupMemberTable, ChatGroupInvitationTable, ChatGroupMessageTable, ChatGroupReportTable)

    override fun exportMember(memberId: Uuid): JsonElement = build(memberId = memberId, thirdParty = false)

    /** V1.9.388 -- for an administrator: memberships and invitations stay (metadata); texts and reports are counts only. */
    override fun exportMemberForThirdParty(memberId: Uuid): JsonElement = build(memberId = memberId, thirdParty = true)

    private fun build(
        memberId: Uuid,
        thirdParty: Boolean,
    ): JsonElement =
        buildJsonObject {
            putJsonArray("memberships") {
                GroupChatStore.membershipsForExport(memberId).forEach { (group, membership) ->
                    add(
                        buildJsonObject {
                            put("groupName", group.name)
                            put("groupRole", membership.groupRole.name)
                            put("joinedAt", membership.joinedAt.toString())
                            put("leftAt", membership.leftAt?.toString())
                            put("leftReason", membership.leftReason)
                            put("lastReadAt", membership.lastReadSentAt?.toString())
                            put("muted", membership.muted)
                        },
                    )
                }
            }
            if (thirdParty) {
                putJsonArray("ownMessages") {
                    GroupChatStore
                        .ownTextMessagesForExport(memberId)
                        .groupingBy { (group, _) -> group.name }
                        .eachCount()
                        .toSortedMap()
                        .forEach { (groupName, count) ->
                            add(
                                buildJsonObject {
                                    put("groupName", groupName)
                                    put("messageCount", count)
                                    put("contentWithheld", true)
                                },
                            )
                        }
                }
                put(
                    "ownReports",
                    buildJsonObject {
                        put("count", GroupChatStore.ownReportsForExport(memberId).size)
                        put("contentWithheld", true)
                    },
                )
            } else {
                putJsonArray("ownMessages") {
                    GroupChatStore.ownTextMessagesForExport(memberId).forEach { (group, message) ->
                        add(
                            buildJsonObject {
                                put("groupName", group.name)
                                put("text", if (message.redaction == null) message.body else null)
                                put("sentAt", message.sentAt.toString())
                                put("redaction", message.redaction)
                            },
                        )
                    }
                }
                putJsonArray("ownReports") {
                    GroupChatStore.ownReportsForExport(memberId).forEach { report ->
                        add(
                            buildJsonObject {
                                put("messageId", report.messageId.toString())
                                put("reason", report.reason.name)
                                put("reportedAt", report.createdAt.toString())
                                put("resolved", report.resolvedAt != null)
                            },
                        )
                    }
                }
            }
            putJsonArray("invitations") {
                GroupChatStore.invitationsForExport(memberId).forEach { (group, invitation) ->
                    add(
                        buildJsonObject {
                            put("groupName", group.name)
                            put("direction", if (invitation.inviterId == memberId) "SENT" else "RECEIVED")
                            put("status", invitation.status)
                            put("createdAt", invitation.createdAt.toString())
                            put("respondedAt", invitation.respondedAt?.toString())
                        },
                    )
                }
            }
            putJsonArray("createdGroups") {
                GroupChatStore.groupsCreatedForExport(memberId).forEach { group ->
                    add(
                        buildJsonObject {
                            put("groupName", group.name)
                            put("createdAt", group.createdAt.toString())
                            put("dissolvedAt", group.dissolvedAt?.toString())
                        },
                    )
                }
            }
        }

    /** Tells the group's active members (before the leaver is removed) that the roster changes; always true. */
    private fun signalGroupMembers(groupId: Uuid): Boolean {
        MessagingEventTrigger.onMembersChangedInTx(GroupChatStore.activeMemberIds(groupId))
        return true
    }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val now = DbClock.nowLocalDateTime()
        // Groups in id order, so that two concurrent erasures lock the group rows in the same order.
        var membershipsLeft = 0
        GroupChatStore.openMembershipsOf(memberId).forEach { membership ->
            if (GroupChatStore.lockGroup(membership.groupId) != null &&
                signalGroupMembers(membership.groupId) &&
                GroupChatMembership.leaveInTx(groupId = membership.groupId, memberId = memberId, reason = LEFT_ERASED, now = now)
            ) {
                membershipsLeft++
            }
        }
        GroupChatStore.withdrawAllPendingInvolving(memberId = memberId, now = now)
        val reportsDeleted = GroupChatStore.deleteReportsFiledBy(memberId)
        val messagesErased =
            if (mode ==
                ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED
            ) {
                GroupChatStore.eraseTextMessagesOf(memberId = memberId, now = now)
            } else {
                0
            }
        return listOf(
            TableErasureOutcome(table = "chat_group_member", rowsAnonymized = membershipsLeft),
            TableErasureOutcome(table = "chat_group_invitation"),
            TableErasureOutcome(table = "chat_group_report", rowsDeleted = reportsDeleted),
            if (mode == ErasureMode.HARD_DELETE_WHERE_UNCONSTRAINED) {
                TableErasureOutcome(table = "chat_group_message", rowsAnonymized = messagesErased)
            } else {
                TableErasureOutcome(
                    table = "chat_group_message",
                    rowsRetained = GroupChatStore.ownTextMessagesForExport(memberId).size,
                    retentionReason = "Der Gesprächsverlauf der übrigen Mitglieder bleibt erhalten",
                )
            },
            TableErasureOutcome(table = "chat_group"),
        )
    }
}
