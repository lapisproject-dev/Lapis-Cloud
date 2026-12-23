package network.lapis.cloud.client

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
import network.lapis.cloud.shared.domain.DirectMessageRecipientDto
import network.lapis.cloud.shared.rpc.IDirectMessageService
import network.lapis.cloud.shared.rpc.IGroupChatService

/**
 * V1.9.382 -- the RPC surface of the group chat screens: an interface so DOM tests can drive them without a server. Exceptions propagate (the
 * caller decides whether a refusal is shown inline or as a toast).
 */
internal interface GroupChatRpc {
    suspend fun createGroup(name: String): ChatGroupSummaryDto

    suspend fun listMyGroups(): List<ChatGroupSummaryDto>

    suspend fun getGroup(groupId: String): ChatGroupDetailDto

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

    suspend fun markGroupRead(
        groupId: String,
        upToMessageId: String,
    ): Int

    suspend fun retractOwnGroupMessage(
        groupId: String,
        messageId: String,
    )

    suspend fun inviteToGroup(
        groupId: String,
        inviteeId: String,
    ): ChatGroupInvitationDto

    suspend fun withdrawGroupInvitation(invitationId: String)

    suspend fun listMyGroupInvitations(): List<ChatGroupInvitationDto>

    suspend fun listGroupPendingInvitations(groupId: String): List<ChatGroupInvitationDto>

    suspend fun acceptGroupInvitation(invitationId: String): ChatGroupSummaryDto

    suspend fun declineGroupInvitation(invitationId: String)

    suspend fun leaveGroup(groupId: String)

    suspend fun dissolveGroup(groupId: String)

    suspend fun setGroupMemberRole(
        groupId: String,
        memberId: String,
        role: ChatGroupRole,
    )

    suspend fun transferGroupOwnership(
        groupId: String,
        memberId: String,
    )

    suspend fun removeGroupMember(
        groupId: String,
        memberId: String,
    )

    suspend fun hideGroupMessage(
        groupId: String,
        messageId: String,
    )

    suspend fun reportGroupMessage(
        groupId: String,
        messageId: String,
        reason: ChatGroupReportReason,
    )

    suspend fun listGroupReports(groupId: String): List<ChatGroupReportDto>

    suspend fun resolveGroupReport(
        groupId: String,
        reportId: String,
    )

    suspend fun listEscalatedGroupReports(): List<ChatGroupEscalatedReportDto>

    suspend fun resolveEscalatedGroupReport(reportId: String)

    suspend fun searchMembers(query: String): List<DirectMessageRecipientDto>

    suspend fun blockSender(memberId: String)
}

internal fun liveGroupChatRpc(): GroupChatRpc =
    object : GroupChatRpc {
        private val service get() = rpcService<IGroupChatService>()

        override suspend fun createGroup(name: String) = service.createGroup(name)

        override suspend fun listMyGroups() = service.listMyGroups()

        override suspend fun getGroup(groupId: String) = service.getGroup(groupId)

        override suspend fun listGroupMessages(
            groupId: String,
            beforeSentAt: LocalDateTime?,
            beforeId: String?,
            limit: Int,
        ) = service.listGroupMessages(groupId, beforeSentAt, beforeId, limit)

        override suspend fun sendGroupMessage(
            groupId: String,
            body: String,
        ) = service.sendGroupMessage(groupId, body)

        override suspend fun markGroupRead(
            groupId: String,
            upToMessageId: String,
        ) = service.markGroupRead(groupId, upToMessageId)

        override suspend fun retractOwnGroupMessage(
            groupId: String,
            messageId: String,
        ) = service.retractOwnGroupMessage(groupId, messageId)

        override suspend fun inviteToGroup(
            groupId: String,
            inviteeId: String,
        ) = service.inviteToGroup(groupId, inviteeId)

        override suspend fun withdrawGroupInvitation(invitationId: String) = service.withdrawGroupInvitation(invitationId)

        override suspend fun listMyGroupInvitations() = service.listMyGroupInvitations()

        override suspend fun listGroupPendingInvitations(groupId: String) = service.listGroupPendingInvitations(groupId)

        override suspend fun acceptGroupInvitation(invitationId: String) = service.acceptGroupInvitation(invitationId)

        override suspend fun declineGroupInvitation(invitationId: String) = service.declineGroupInvitation(invitationId)

        override suspend fun leaveGroup(groupId: String) = service.leaveGroup(groupId)

        override suspend fun dissolveGroup(groupId: String) = service.dissolveGroup(groupId)

        override suspend fun setGroupMemberRole(
            groupId: String,
            memberId: String,
            role: ChatGroupRole,
        ) = service.setGroupMemberRole(groupId, memberId, role)

        override suspend fun transferGroupOwnership(
            groupId: String,
            memberId: String,
        ) = service.transferGroupOwnership(groupId, memberId)

        override suspend fun removeGroupMember(
            groupId: String,
            memberId: String,
        ) = service.removeGroupMember(groupId, memberId)

        override suspend fun hideGroupMessage(
            groupId: String,
            messageId: String,
        ) = service.hideGroupMessage(groupId, messageId)

        override suspend fun reportGroupMessage(
            groupId: String,
            messageId: String,
            reason: ChatGroupReportReason,
        ) = service.reportGroupMessage(groupId, messageId, reason)

        override suspend fun listGroupReports(groupId: String) = service.listGroupReports(groupId)

        override suspend fun resolveGroupReport(
            groupId: String,
            reportId: String,
        ) = service.resolveGroupReport(groupId, reportId)

        override suspend fun listEscalatedGroupReports() = service.listEscalatedGroupReports()

        override suspend fun resolveEscalatedGroupReport(reportId: String) = service.resolveEscalatedGroupReport(reportId)

        override suspend fun searchMembers(query: String) = rpcService<IDirectMessageService>().searchMessageRecipients(query)

        override suspend fun blockSender(memberId: String) = rpcService<IDirectMessageService>().blockMessageSender(memberId)
    }
