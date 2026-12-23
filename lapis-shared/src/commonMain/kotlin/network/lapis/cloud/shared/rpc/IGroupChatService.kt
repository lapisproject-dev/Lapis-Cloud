package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.ChatGroupDetailDto
import network.lapis.cloud.shared.domain.ChatGroupEscalatedReportDto
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupMessageDto
import network.lapis.cloud.shared.domain.ChatGroupMessagePageDto
import network.lapis.cloud.shared.domain.ChatGroupReportDto
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSummaryDto
import network.lapis.cloud.shared.domain.GroupChatRules

/**
 * V1.9.380 -- group chats of organization members (ACTIVE only). Every method first checks the instance switch (refused with
 * [GroupChatDisabledException] while it is off) and the caller's status.
 *
 * **No existence oracle:** an unknown, malformed, foreign, dissolved or left group, and a foreign or unknown message, are ALL answered with the
 * same [GroupChatUnavailableException]; the same holds for invitations ([GroupChatInvitationUnavailableException]). Blocking a person is done
 * with [IDirectMessageService.blockMessageSender] / [IDirectMessageService.unblockMessageSender]: `direct_message_block` is the only truth.
 *
 * **Registered LAST** in `Application.kt`; new methods go to the END of this interface (Kilua numbers the routes by position).
 */
@RpcService
interface IGroupChatService {
    /** At most [GroupChatRules.MAX_ACTIVE_MEMBERSHIPS] memberships in total: more is a [GroupChatMembershipLimitException]. */
    suspend fun createGroup(name: String): ChatGroupSummaryDto

    /** Active memberships, most recent activity first, at most [GroupChatRules.MAX_ACTIVE_MEMBERSHIPS] (200). */
    suspend fun listMyGroups(): List<ChatGroupSummaryDto>

    suspend fun getGroup(groupId: String): ChatGroupDetailDto

    /** Newest first. Both cursor parts `null` = from the newest message; exactly one of them set is a [ConflictException]. Only messages since the caller's current joining. */
    suspend fun listGroupMessages(
        groupId: String,
        beforeSentAt: LocalDateTime?,
        beforeId: String?,
        limit: Int,
    ): ChatGroupMessagePageDto

    suspend fun sendGroupMessage(
        groupId: String,
        body: String,
    ): ChatGroupMessageDto

    /** The read pointer only moves forward. Returns the remaining unread count (capped). */
    suspend fun markGroupRead(
        groupId: String,
        upToMessageId: String,
    ): Int

    /** Frozen while a report is open: [GroupChatUnavailableException] (the reporter is never disclosed). */
    suspend fun retractOwnGroupMessage(
        groupId: String,
        messageId: String,
    )

    /** OWNER or MODERATOR. */
    suspend fun inviteToGroup(
        groupId: String,
        inviteeId: String,
    ): ChatGroupInvitationDto

    /** The inviter, or an OWNER or MODERATOR of the group. */
    suspend fun withdrawGroupInvitation(invitationId: String)

    /** Incoming pending invitations. */
    suspend fun listMyGroupInvitations(): List<ChatGroupInvitationDto>

    /** OWNER or MODERATOR. */
    suspend fun listGroupPendingInvitations(groupId: String): List<ChatGroupInvitationDto>

    /** Over the membership limit: [GroupChatMembershipLimitException]; the invitation stays pending. */
    suspend fun acceptGroupInvitation(invitationId: String): ChatGroupSummaryDto

    suspend fun declineGroupInvitation(invitationId: String)

    suspend fun leaveGroup(groupId: String)

    /** OWNER only. */
    suspend fun dissolveGroup(groupId: String)

    /** OWNER only: MODERATOR or MEMBER for an active member. */
    suspend fun setGroupMemberRole(
        groupId: String,
        memberId: String,
        role: ChatGroupRole,
    )

    /** OWNER only; the caller becomes a MODERATOR. */
    suspend fun transferGroupOwnership(
        groupId: String,
        memberId: String,
    )

    /** OWNER removes MODERATOR and MEMBER; a MODERATOR removes MEMBER only; nobody removes the OWNER. */
    suspend fun removeGroupMember(
        groupId: String,
        memberId: String,
    )

    /**
     * OWNER or MODERATOR. A message with an escalated open report: board only ([GroupChatUnavailableException]); with an ordinary open report:
     * allowed, the report stays open; the own message with any open report: frozen like the retraction.
     */
    suspend fun hideGroupMessage(
        groupId: String,
        messageId: String,
    )

    suspend fun reportGroupMessage(
        groupId: String,
        messageId: String,
        reason: ChatGroupReportReason,
    )

    /** OWNER or MODERATOR: the open reports of the group (not those against the caller's own messages). */
    suspend fun listGroupReports(groupId: String): List<ChatGroupReportDto>

    suspend fun resolveGroupReport(
        groupId: String,
        reportId: String,
    )

    /** Role: BOARD only. */
    suspend fun listEscalatedGroupReports(): List<ChatGroupEscalatedReportDto>

    /** Role: BOARD only. */
    suspend fun resolveEscalatedGroupReport(reportId: String)

    suspend fun setGroupMuted(
        groupId: String,
        muted: Boolean,
    )

    /**
     * V1.9.382: the sum of the caller's unread group messages, capped at [network.lapis.cloud.shared.domain.GroupChatRules.UNREAD_CAP]; 0 while
     * the instance switch is off. Always the LAST method of this interface (Kilua numbers the methods by position).
     */
    suspend fun unreadGroupTotal(): Int
}
