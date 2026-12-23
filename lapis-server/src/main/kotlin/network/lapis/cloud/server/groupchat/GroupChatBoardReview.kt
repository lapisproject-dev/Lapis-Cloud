package network.lapis.cloud.server.groupchat

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.messaging.MessagingEventTrigger
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.ChatGroupEscalatedReportDto
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.380 -- the ONLY file of the group chats that looks at a role: the board's view of reports against an OWNER or MODERATOR. It reads NO group
 * and NO conversation: only the open, escalated reports and exactly the reported message of each (reason, time, sender name, text) -- no group
 * name, no reporter, no other message. The store functions it uses are bound to a report (a tripwire test pins that this file never touches a
 * message table directly). Only members whose stored base role is BOARD qualify (not ADMIN: the administrator right alone gives no access).
 * Every function runs inside a `transaction {}` in which `requireActiveMembership` already succeeded.
 */
internal object GroupChatBoardReview {
    fun requireBoard(current: CurrentMember) {
        if (current.baseRole != AccountRole.BOARD) throw ForbiddenException()
    }

    fun listInTx(current: CurrentMember): List<ChatGroupEscalatedReportDto> {
        requireBoard(current)
        val rows = GroupChatStore.openEscalatedReports().filter { it.messageSenderId != current.memberId }
        val senderIds = rows.mapNotNull { it.messageSenderId }.toSet()
        val names =
            if (senderIds.isEmpty()) {
                emptyMap()
            } else {
                MemberTable
                    .selectAll()
                    .where { MemberTable.id inList senderIds }
                    .associate { it[MemberTable.id] to it[MemberTable.displayName] }
            }
        return rows.map { row ->
            ChatGroupEscalatedReportDto(
                id = row.id.toString(),
                reason = row.reason,
                createdAt = row.createdAt,
                senderDisplayName = row.messageSenderId?.let { names[it] } ?: "",
                body = if (row.messageRedaction == null) row.messageBody else null,
                visibility = visibilityOf(row.messageRedaction),
            )
        }
    }

    /** Resolves one escalated report. Unknown, malformed (the caller parses), not escalated or already resolved: all the same exception. */
    fun resolveInTx(
        current: CurrentMember,
        reportId: Uuid,
        now: LocalDateTime,
    ) {
        requireBoard(current)
        val row = GroupChatStore.findReport(reportId)
        if (row == null || !row.escalatedToBoard || row.resolvedAt != null) throw GroupChatUnavailableException()
        // A board member never rules on a report about their own message (same rule as inside the group).
        if (row.messageSenderId == current.memberId) throw GroupChatUnavailableException()
        if (!GroupChatStore.resolveReport(id = reportId, by = current.memberId, now = now)) throw GroupChatUnavailableException()
        // V1.9.382: the "with the board" badge disappears for the group's leadership only; the board itself gets no signal.
        MessagingEventTrigger.onMembersChangedInTx(GroupChatStore.leadershipIds(groupId = row.groupId, excluding = row.messageSenderId))
        AuditLogRecorder.record(
            actorMemberId = current.memberId,
            actorRole = current.role,
            entityType = AuditEntityType.CHAT_GROUP,
            entityId = row.groupId,
            action = AuditAction.UPDATE,
            after = "{\"escalatedReportResolved\":\"$reportId\"}",
            occurredAt = now,
        )
    }
}
