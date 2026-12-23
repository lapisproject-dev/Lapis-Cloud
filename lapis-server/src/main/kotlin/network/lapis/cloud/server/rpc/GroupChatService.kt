package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.groupchat.GroupChatAccess
import network.lapis.cloud.server.groupchat.GroupChatAudit
import network.lapis.cloud.server.groupchat.GroupChatBoardReview
import network.lapis.cloud.server.groupchat.GroupChatMembership
import network.lapis.cloud.server.groupchat.GroupChatRateLimiter
import network.lapis.cloud.server.groupchat.GroupChatStore
import network.lapis.cloud.server.groupchat.GroupChatSwitch
import network.lapis.cloud.server.groupchat.GroupRow
import network.lapis.cloud.server.groupchat.INVITATION_ACCEPTED
import network.lapis.cloud.server.groupchat.INVITATION_DECLINED
import network.lapis.cloud.server.groupchat.INVITATION_PENDING
import network.lapis.cloud.server.groupchat.INVITATION_WITHDRAWN
import network.lapis.cloud.server.groupchat.InvitationRow
import network.lapis.cloud.server.groupchat.LEFT_LEFT
import network.lapis.cloud.server.groupchat.LEFT_REMOVED
import network.lapis.cloud.server.groupchat.MembershipRow
import network.lapis.cloud.server.groupchat.MessageRow
import network.lapis.cloud.server.groupchat.OpenReportState
import network.lapis.cloud.server.groupchat.REDACTION_MODERATED
import network.lapis.cloud.server.groupchat.REDACTION_RETRACTED
import network.lapis.cloud.server.groupchat.visibilityOf
import network.lapis.cloud.server.messaging.DirectMessageBlockStore
import network.lapis.cloud.server.messaging.MessagingEventTrigger
import network.lapis.cloud.server.push.PushTrigger
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.ChatGroupDetailDto
import network.lapis.cloud.shared.domain.ChatGroupEscalatedReportDto
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupMemberDto
import network.lapis.cloud.shared.domain.ChatGroupMessageDto
import network.lapis.cloud.shared.domain.ChatGroupMessageKind
import network.lapis.cloud.shared.domain.ChatGroupMessagePageDto
import network.lapis.cloud.shared.domain.ChatGroupMessageVisibility
import network.lapis.cloud.shared.domain.ChatGroupReportDto
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSummaryDto
import network.lapis.cloud.shared.domain.ChatGroupSystemEvent
import network.lapis.cloud.shared.domain.GroupChatRules
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.DirectMessageRecipientUnavailableException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.GroupChatDisabledException
import network.lapis.cloud.shared.rpc.GroupChatFullException
import network.lapis.cloud.shared.rpc.GroupChatInvitationUnavailableException
import network.lapis.cloud.shared.rpc.GroupChatMembershipLimitException
import network.lapis.cloud.shared.rpc.GroupChatOwnedLimitException
import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import network.lapis.cloud.shared.rpc.IGroupChatService
import network.lapis.cloud.shared.rpc.RateLimitedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * V1.9.380 -- group chats of organization members (part 1a, server only). Every method runs through [groupTx], which in this order: reads the
 * session, checks the instance switch ([GroupChatDisabledException]), charges the rate limit (OUTSIDE every `transaction {}`: Exposed retries would
 * count twice), then opens ONE transaction whose first step is `requireActiveMembership` (ACTIVE members only).
 *
 * **Lock order** (see `docs/architecture/row-locks.adoc`): `member` row(s) -- two of them ordered by id -- then the group row, then the member /
 * invitation / message / report rows, the audit entry last.
 *
 * **No existence oracle.** Every way a group can be unreachable is the same [GroupChatUnavailableException]; every way an invitation can be
 * unreachable is the same [GroupChatInvitationUnavailableException]; a person who cannot be invited is the same
 * [DirectMessageRecipientUnavailableException]. A rights violation inside a group the caller IS a member of is a [ForbiddenException] (the
 * membership is already known to the caller). **V1.9.381: a message with an open report is frozen** (see [retractOwnGroupMessage] and
 * [hideGroupMessage]; the freeze is derived from the open report rows, never stored). Nothing here reads a role to decide who may READ: reading needs an open membership, period.
 */
class GroupChatService(
    private val call: ApplicationCall,
    private val rateLimiter: GroupChatRateLimiter,
) : IGroupChatService {
    /** A service with its own, fresh limiter -- for callers that do not share the application's instance. */
    constructor(call: ApplicationCall) : this(call = call, rateLimiter = GroupChatRateLimiter())

    private val ownerOrModerator = setOf(ChatGroupRole.OWNER, ChatGroupRole.MODERATOR)

    override suspend fun createGroup(name: String): ChatGroupSummaryDto {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > GroupChatRules.NAME_MAX || trimmed.any { it.isISOControl() }) {
            throw ConflictException("Invalid group name")
        }
        return groupTx(write = true, limit = rateLimiter::checkAndRecordCreate) { current, now ->
            val caller = current.memberId
            if (GroupChatStore.countOwnedActiveGroups(caller) >=
                GroupChatRules.MAX_OWNED_ACTIVE_GROUPS
            ) {
                throw GroupChatOwnedLimitException()
            }
            if (GroupChatStore.countActiveMembershipsOf(caller) >= GroupChatRules.MAX_ACTIVE_MEMBERSHIPS) {
                throw GroupChatMembershipLimitException()
            }
            val groupId = Uuid.random()
            GroupChatStore.insertGroup(id = groupId, name = trimmed, createdBy = caller, now = now)
            GroupChatStore.insertMembership(groupId = groupId, memberId = caller, role = ChatGroupRole.OWNER, now = now)
            GroupChatStore.insertSystem(groupId = groupId, event = ChatGroupSystemEvent.CREATED, subjectMemberId = caller, now = now)
            GroupChatAudit.record(
                actorMemberId = caller,
                groupId = groupId,
                action = AuditAction.CREATE,
                snapshot = "{\"memberCount\":1}",
                now = now,
            )
            val group = checkNotNull(GroupChatStore.findGroup(groupId))
            MessagingEventTrigger.onMembersChangedInTx(listOf(caller))
            summaryOf(
                group = group,
                membership = checkNotNull(GroupChatStore.activeMembership(groupId = groupId, memberId = caller)),
                blocked = DirectMessageBlockStore.blockedBy(caller),
            )
        }
    }

    override suspend fun listMyGroups(): List<ChatGroupSummaryDto> =
        groupTx(write = false) { current, _ ->
            val caller = current.memberId
            val blocked = DirectMessageBlockStore.blockedBy(caller)
            GroupChatStore
                .activeMembershipsOf(memberId = caller)
                .mapNotNull { membership ->
                    GroupChatStore.findGroup(membership.groupId)?.let { summaryOf(group = it, membership = membership, blocked = blocked) }
                }.sortedWith(compareByDescending<ChatGroupSummaryDto> { it.lastActivityAt }.thenBy { it.id })
                .take(GroupChatRules.MAX_ACTIVE_MEMBERSHIPS)
        }

    override suspend fun getGroup(groupId: String): ChatGroupDetailDto {
        val group = parseGroupId(groupId)
        return groupTx(write = false) { current, _ ->
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = current.memberId, lockGroup = false)
            val members = GroupChatStore.activeMembers(group)
            val names = namesOf(members.map { it.memberId })
            ChatGroupDetailDto(
                id = group.toString(),
                name = active.group.name,
                myRole = active.membership.groupRole,
                createdAt = active.group.createdAt,
                muted = active.membership.muted,
                members =
                    members.map {
                        ChatGroupMemberDto(
                            memberId = it.memberId.toString(),
                            displayName = names[it.memberId].orEmpty(),
                            role = it.groupRole,
                            joinedAt = it.joinedAt,
                        )
                    },
            )
        }
    }

    override suspend fun listGroupMessages(
        groupId: String,
        beforeSentAt: LocalDateTime?,
        beforeId: String?,
        limit: Int,
    ): ChatGroupMessagePageDto {
        val group = parseGroupId(groupId)
        if ((beforeSentAt == null) != (beforeId == null)) throw ConflictException("Invalid cursor")
        val cursorId = beforeId?.let { raw -> runCatching { Uuid.parse(raw) }.getOrElse { throw ConflictException("Invalid cursor") } }
        val pageSize = limit.coerceIn(1, GroupChatRules.PAGE_MAX)
        return groupTx(write = false) { current, _ ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = false)
            val rows =
                GroupChatStore.messagePage(
                    groupId = group,
                    since = active.membership.joinedAt,
                    beforeSentAt = beforeSentAt,
                    beforeId = cursorId,
                    limit = pageSize + 1,
                )
            val items = rows.take(pageSize)
            val next = if (rows.size > pageSize) items.last() else null
            ChatGroupMessagePageDto(
                items = toMessageDtos(rows = items, caller = caller, blocked = DirectMessageBlockStore.blockedBy(caller)),
                nextBeforeSentAt = next?.sentAt,
                nextBeforeId = next?.id?.toString(),
            )
        }
    }

    override suspend fun sendGroupMessage(
        groupId: String,
        body: String,
    ): ChatGroupMessageDto {
        val group = parseGroupId(groupId)
        return groupTx(write = true, limit = rateLimiter::checkAndRecordSend) { current, now ->
            val caller = current.memberId
            GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = true)
            val trimmed = validateDirectMessageBody(body)
            val id = GroupChatStore.insertText(groupId = group, senderId = caller, body = trimmed, now = now)
            notifyGroupInTx(group)
            // V1.9.384: hands (group, sender) to the push poller AFTER the commit; ids only, never fails the send.
            PushTrigger.onGroupMessageInTx(groupId = group, senderId = caller)
            toMessageDtos(
                rows = listOf(checkNotNull(GroupChatStore.findMessage(groupId = group, messageId = id))),
                caller = caller,
                blocked = emptySet(),
            ).single()
        }
    }

    override suspend fun markGroupRead(
        groupId: String,
        upToMessageId: String,
    ): Int {
        val group = parseGroupId(groupId)
        val messageId = parseGroupId(upToMessageId)
        return groupTx(write = false) { current, _ ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = false)
            val message = GroupChatStore.findMessage(groupId = group, messageId = messageId)
            if (message == null || message.sentAt < active.membership.joinedAt) throw GroupChatUnavailableException()
            // Signal only when the pointer moved; otherwise the caller's own signal would trigger a reload loop.
            if (GroupChatStore.advanceReadPointer(membershipId = active.membership.id, messageId = message.id, sentAt = message.sentAt)) {
                MessagingEventTrigger.onMembersChangedInTx(listOf(caller))
            }
            val fresh = checkNotNull(GroupChatStore.activeMembership(groupId = group, memberId = caller))
            GroupChatStore.unreadCount(membership = fresh, ignoredSenders = DirectMessageBlockStore.blockedBy(caller))
        }
    }

    override suspend fun retractOwnGroupMessage(
        groupId: String,
        messageId: String,
    ) {
        val group = parseGroupId(groupId)
        val message = parseGroupId(messageId)
        groupTx(write = true) { current, now ->
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = current.memberId, lockGroup = true)
            val row = GroupChatStore.findMessage(groupId = group, messageId = message)
            if (row == null ||
                row.kind != ChatGroupMessageKind.TEXT ||
                row.senderId != current.memberId ||
                row.sentAt < active.membership.joinedAt
            ) {
                throw GroupChatUnavailableException()
            }
            // Frozen while a report is open. Checked AFTER the sender/existence checks: only the real sender can ever see this refusal, and
            // it is the same fixed answer as for any other unavailable action (no reporter, reason or count is disclosed).
            if (GroupChatStore.openReportState(messageId = row.id) != OpenReportState.NONE) throw GroupChatUnavailableException()
            GroupChatStore.redact(messageId = row.id, redaction = REDACTION_RETRACTED, now = now)
            notifyGroupInTx(group)
        }
    }

    override suspend fun inviteToGroup(
        groupId: String,
        inviteeId: String,
    ): ChatGroupInvitationDto {
        val group = parseGroupId(groupId)
        val invitee = runCatching { Uuid.parse(inviteeId) }.getOrElse { throw DirectMessageRecipientUnavailableException() }
        return groupTx(write = true, lockAlso = invitee, limit = rateLimiter::checkAndRecordInvite) { current, now ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = true)
            if (active.membership.groupRole !in ownerOrModerator) throw ForbiddenException()
            // Every check always runs (equal work for every refusal reason).
            val refusal = directMessageRecipientRefusal(senderId = caller, recipientId = invitee)
            val discoverable =
                MemberTable
                    .selectAll()
                    .where { MemberTable.id eq invitee }
                    .singleOrNull()
                    ?.get(MemberTable.dmDiscoverable) ?: false
            val hasConversation = GroupChatStore.hasDirectMessageBetween(a = caller, b = invitee)
            if (refusal != null || !(discoverable || hasConversation)) throw DirectMessageRecipientUnavailableException()
            if (GroupChatStore.activeMembership(groupId = group, memberId = invitee) !=
                null
            ) {
                throw ConflictException("Already a member of this group")
            }
            GroupChatStore
                .pendingInvitation(
                    groupId = group,
                    inviteeId = invitee,
                )?.let { return@groupTx invitationDto(row = it, group = active.group) }
            val activeCount = GroupChatStore.countActiveMembers(group)
            if (activeCount + GroupChatStore.countPendingInvitations(group) >= GroupChatRules.MAX_MEMBERS) throw GroupChatFullException()
            val id = GroupChatStore.insertPendingInvitation(groupId = group, inviterId = caller, inviteeId = invitee, now = now)
            MessagingEventTrigger.onMembersChangedInTx(listOf(invitee) + GroupChatStore.leadershipIds(groupId = group))
            val row =
                checkNotNull(
                    if (id !=
                        null
                    ) {
                        GroupChatStore.findInvitation(id)
                    } else {
                        GroupChatStore.pendingInvitation(groupId = group, inviteeId = invitee)
                    },
                )
            invitationDto(row = row, group = active.group)
        }
    }

    override suspend fun withdrawGroupInvitation(invitationId: String) {
        val id = parseInvitationId(invitationId)
        groupTx(write = true) { current, now ->
            val caller = current.memberId
            val (invitation, _) = lockedPendingInvitation(id)
            val moderates = GroupChatStore.activeMembership(groupId = invitation.groupId, memberId = caller)?.groupRole in ownerOrModerator
            if (invitation.inviterId != caller && !moderates) throw GroupChatInvitationUnavailableException()
            GroupChatStore.respondToInvitation(id = id, status = INVITATION_WITHDRAWN, now = now)
            MessagingEventTrigger.onMembersChangedInTx(
                listOf(invitation.inviteeId) + GroupChatStore.leadershipIds(groupId = invitation.groupId),
            )
        }
    }

    override suspend fun listMyGroupInvitations(): List<ChatGroupInvitationDto> =
        groupTx(write = false) { current, _ ->
            GroupChatStore.pendingInvitationsOfInvitee(current.memberId).mapNotNull { row ->
                GroupChatStore.findGroup(row.groupId)?.takeIf { it.dissolvedAt == null }?.let { invitationDto(row = row, group = it) }
            }
        }

    override suspend fun listGroupPendingInvitations(groupId: String): List<ChatGroupInvitationDto> {
        val group = parseGroupId(groupId)
        return groupTx(write = false) { current, _ ->
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = current.memberId, lockGroup = false)
            if (active.membership.groupRole !in ownerOrModerator) throw ForbiddenException()
            GroupChatStore.pendingInvitationsOfGroup(group).map { invitationDto(row = it, group = active.group) }
        }
    }

    override suspend fun acceptGroupInvitation(invitationId: String): ChatGroupSummaryDto {
        val id = parseInvitationId(invitationId)
        return groupTx(write = true) { current, now ->
            val caller = current.memberId
            if (GroupChatStore.findInvitation(id)?.inviteeId != caller) throw GroupChatInvitationUnavailableException()
            val (invitation, group) = lockedPendingInvitation(id)
            // A block between the invitation and the acceptance (either way, also the finder block) voids the invitation.
            if (directMessageRecipientRefusal(senderId = caller, recipientId = invitation.inviterId) != null) {
                throw GroupChatInvitationUnavailableException()
            }
            if (GroupChatStore.activeMembership(groupId = group.id, memberId = caller) !=
                null
            ) {
                throw GroupChatInvitationUnavailableException()
            }
            if (GroupChatStore.countActiveMembers(group.id) >= GroupChatRules.MAX_MEMBERS) throw GroupChatFullException()
            // Serialised by the caller's member lock (groupTx write). Not checked on invite: that would tell the inviter how many groups the invitee is in.
            if (GroupChatStore.countActiveMembershipsOf(caller) >= GroupChatRules.MAX_ACTIVE_MEMBERSHIPS) {
                throw GroupChatMembershipLimitException()
            }
            GroupChatStore.insertMembership(groupId = group.id, memberId = caller, role = ChatGroupRole.MEMBER, now = now)
            GroupChatStore.respondToInvitation(id = id, status = INVITATION_ACCEPTED, now = now)
            GroupChatStore.insertSystem(groupId = group.id, event = ChatGroupSystemEvent.JOINED, subjectMemberId = caller, now = now)
            notifyGroupInTx(group.id)
            summaryOf(
                group = group,
                membership = checkNotNull(GroupChatStore.activeMembership(groupId = group.id, memberId = caller)),
                blocked = DirectMessageBlockStore.blockedBy(caller),
            )
        }
    }

    override suspend fun declineGroupInvitation(invitationId: String) {
        val id = parseInvitationId(invitationId)
        groupTx(write = true) { current, now ->
            if (GroupChatStore.findInvitation(id)?.inviteeId != current.memberId) throw GroupChatInvitationUnavailableException()
            val (invitation, _) = lockedPendingInvitation(id)
            GroupChatStore.respondToInvitation(id = id, status = INVITATION_DECLINED, now = now)
            MessagingEventTrigger.onMembersChangedInTx(
                listOf(current.memberId) + GroupChatStore.leadershipIds(groupId = invitation.groupId),
            )
        }
    }

    override suspend fun leaveGroup(groupId: String) {
        val group = parseGroupId(groupId)
        groupTx(write = true) { current, now ->
            GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = current.memberId, lockGroup = true)
            // Read BEFORE the change: the leaver and everybody who stays (or who sees the group dissolve) get the signal.
            notifyGroupInTx(group)
            GroupChatMembership.leaveInTx(groupId = group, memberId = current.memberId, reason = LEFT_LEFT, now = now)
        }
    }

    override suspend fun dissolveGroup(groupId: String) {
        val group = parseGroupId(groupId)
        groupTx(write = true) { current, now ->
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = current.memberId, lockGroup = true)
            if (active.membership.groupRole != ChatGroupRole.OWNER) throw ForbiddenException()
            notifyGroupInTx(group)
            GroupChatMembership.dissolveInTx(groupId = group, actorMemberId = current.memberId, now = now)
        }
    }

    override suspend fun setGroupMemberRole(
        groupId: String,
        memberId: String,
        role: ChatGroupRole,
    ) {
        val group = parseGroupId(groupId)
        val target = parseGroupMemberId(memberId)
        groupTx(write = true, lockAlso = target) { current, now ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = true)
            if (active.membership.groupRole != ChatGroupRole.OWNER) throw ForbiddenException()
            if (role == ChatGroupRole.OWNER || target == caller) throw ConflictException("Use the ownership transfer")
            val membership = GroupChatStore.activeMembership(groupId = group, memberId = target) ?: throw GroupChatUnavailableException()
            GroupChatStore.setRole(membershipId = membership.id, role = role)
            notifyGroupInTx(group)
            GroupChatAudit.record(
                actorMemberId = caller,
                groupId = group,
                action = AuditAction.UPDATE,
                snapshot = "{\"roleChanged\":true,\"memberId\":\"$target\",\"role\":\"${role.name}\"}",
                now = now,
            )
        }
    }

    override suspend fun transferGroupOwnership(
        groupId: String,
        memberId: String,
    ) {
        val group = parseGroupId(groupId)
        val target = parseGroupMemberId(memberId)
        groupTx(write = true, lockAlso = target) { current, now ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = true)
            if (active.membership.groupRole != ChatGroupRole.OWNER) throw ForbiddenException()
            val membership = GroupChatStore.activeMembership(groupId = group, memberId = target) ?: throw GroupChatUnavailableException()
            if (target == caller) throw ConflictException("The caller already owns this group")
            if (lockedMemberStatus(target) != MemberStatus.ACTIVE) throw ConflictException("This member cannot take over the group")
            GroupChatStore.setRole(membershipId = membership.id, role = ChatGroupRole.OWNER)
            GroupChatStore.setRole(membershipId = active.membership.id, role = ChatGroupRole.MODERATOR)
            notifyGroupInTx(group)
            GroupChatStore.insertSystem(
                groupId = group,
                event = ChatGroupSystemEvent.OWNER_TRANSFERRED,
                subjectMemberId = target,
                now = now,
            )
            GroupChatAudit.record(
                actorMemberId = caller,
                groupId = group,
                action = AuditAction.UPDATE,
                snapshot = "{\"ownerChanged\":true,\"newOwnerId\":\"$target\"}",
                now = now,
            )
        }
    }

    override suspend fun removeGroupMember(
        groupId: String,
        memberId: String,
    ) {
        val group = parseGroupId(groupId)
        val target = parseGroupMemberId(memberId)
        groupTx(write = true, lockAlso = target) { current, now ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = true)
            val callerRole = active.membership.groupRole
            if (callerRole !in ownerOrModerator) throw ForbiddenException()
            val membership = GroupChatStore.activeMembership(groupId = group, memberId = target) ?: throw GroupChatUnavailableException()
            if (target == caller) throw ConflictException("Use leave instead")
            val targetRole = membership.groupRole
            if (targetRole == ChatGroupRole.OWNER || (callerRole == ChatGroupRole.MODERATOR && targetRole != ChatGroupRole.MEMBER)) {
                throw ForbiddenException()
            }
            notifyGroupInTx(group)
            GroupChatMembership.leaveInTx(groupId = group, memberId = target, reason = LEFT_REMOVED, now = now)
            GroupChatAudit.record(
                actorMemberId = caller,
                groupId = group,
                action = AuditAction.UPDATE,
                snapshot = "{\"memberRemoved\":\"$target\"}",
                now = now,
            )
        }
    }

    override suspend fun hideGroupMessage(
        groupId: String,
        messageId: String,
    ) {
        val group = parseGroupId(groupId)
        val message = parseGroupId(messageId)
        groupTx(write = true) { current, now ->
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = current.memberId, lockGroup = true)
            if (active.membership.groupRole !in ownerOrModerator) throw ForbiddenException()
            val row = GroupChatStore.findMessage(groupId = group, messageId = message)
            if (row == null || row.kind != ChatGroupMessageKind.TEXT || row.sentAt < active.membership.joinedAt) {
                throw GroupChatUnavailableException()
            }
            val state = GroupChatStore.openReportState(messageId = row.id)
            // Escalated: only the board decides (resolveEscalatedGroupReport). Own message with any open report: same freeze as the retraction.
            if (state == OpenReportState.ESCALATED || (state == OpenReportState.OPEN && row.senderId == current.memberId)) {
                throw GroupChatUnavailableException()
            }
            if (!GroupChatStore.redact(messageId = row.id, redaction = REDACTION_MODERATED, now = now)) return@groupTx
            notifyGroupInTx(group)
            GroupChatAudit.record(
                actorMemberId = current.memberId,
                groupId = group,
                action = AuditAction.UPDATE,
                snapshot = "{\"messageHidden\":\"${row.id}\"}",
                now = now,
            )
        }
    }

    override suspend fun reportGroupMessage(
        groupId: String,
        messageId: String,
        reason: ChatGroupReportReason,
    ) {
        val group = parseGroupId(groupId)
        val message = parseGroupId(messageId)
        groupTx(write = true, limit = rateLimiter::checkAndRecordReport) { current, now ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = true)
            val row = GroupChatStore.findMessage(groupId = group, messageId = message)
            if (row == null || row.sentAt < active.membership.joinedAt || row.redactedAt != null) throw GroupChatUnavailableException()
            if (row.kind != ChatGroupMessageKind.TEXT || row.senderId == null || row.senderId == caller) {
                throw ConflictException("This message cannot be reported")
            }
            val senderRole = GroupChatStore.latestMembership(groupId = group, memberId = row.senderId)?.groupRole
            GroupChatStore.insertReport(
                messageId = row.id,
                reporterId = caller,
                reason = reason,
                escalated = senderRole in ownerOrModerator,
                now = now,
            )
            // Only the leadership sees reports: a signal to anybody else (or to the sender) would reveal that one exists.
            MessagingEventTrigger.onMembersChangedInTx(GroupChatStore.leadershipIds(groupId = group, excluding = row.senderId))
        }
    }

    override suspend fun listGroupReports(groupId: String): List<ChatGroupReportDto> {
        val group = parseGroupId(groupId)
        return groupTx(write = false) { current, _ ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = false)
            if (active.membership.groupRole !in ownerOrModerator) throw ForbiddenException()
            // A report against the caller's own message is not shown to the caller.
            val rows =
                GroupChatStore
                    .openReportsOfGroup(groupId = group, since = active.membership.joinedAt)
                    .filter { it.messageSenderId != caller }
            val names = namesOf(rows.mapNotNull { it.messageSenderId })
            rows.map { row ->
                ChatGroupReportDto(
                    id = row.id.toString(),
                    messageId = row.messageId.toString(),
                    reason = row.reason,
                    createdAt = row.createdAt,
                    senderDisplayName = row.messageSenderId?.let { names[it] }.orEmpty(),
                    body = if (row.messageRedaction == null) row.messageBody else null,
                    visibility = visibilityOf(row.messageRedaction),
                    escalated = row.escalatedToBoard,
                )
            }
        }
    }

    override suspend fun resolveGroupReport(
        groupId: String,
        reportId: String,
    ) {
        val group = parseGroupId(groupId)
        val report = parseGroupId(reportId)
        groupTx(write = true) { current, now ->
            val caller = current.memberId
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = caller, lockGroup = true)
            if (active.membership.groupRole !in ownerOrModerator) throw ForbiddenException()
            val row = GroupChatStore.findReport(report)
            // Escalated reports (against a moderator or the owner) are closed only by the board.
            if (row == null ||
                row.groupId != group ||
                row.resolvedAt != null ||
                row.messageSenderId == caller ||
                row.escalatedToBoard ||
                row.messageSentAt < active.membership.joinedAt
            ) {
                throw GroupChatUnavailableException()
            }
            if (!GroupChatStore.resolveReport(id = report, by = caller, now = now)) throw GroupChatUnavailableException()
            MessagingEventTrigger.onMembersChangedInTx(GroupChatStore.leadershipIds(groupId = group, excluding = row.messageSenderId))
            GroupChatAudit.record(
                actorMemberId = caller,
                groupId = group,
                action = AuditAction.UPDATE,
                snapshot = "{\"reportResolved\":\"$report\"}",
                now = now,
            )
        }
    }

    override suspend fun listEscalatedGroupReports(): List<ChatGroupEscalatedReportDto> =
        groupTx(write = false) { current, _ -> GroupChatBoardReview.listInTx(current) }

    override suspend fun resolveEscalatedGroupReport(reportId: String) {
        val report = parseGroupId(reportId)
        groupTx(write = true) { current, now -> GroupChatBoardReview.resolveInTx(current = current, reportId = report, now = now) }
    }

    override suspend fun setGroupMuted(
        groupId: String,
        muted: Boolean,
    ) {
        val group = parseGroupId(groupId)
        groupTx(write = false) { current, _ ->
            val active = GroupChatAccess.activeMembershipOrUnavailable(groupId = group, memberId = current.memberId, lockGroup = false)
            GroupChatStore.setMuted(membershipId = active.membership.id, muted = muted)
            MessagingEventTrigger.onMembersChangedInTx(listOf(current.memberId))
        }
    }

    override suspend fun unreadGroupTotal(): Int {
        val current = resolveCurrentMember(call)
        val caller = current.memberId
        // A switched-off instance answers 0 (not an exception): the navigation badge must keep working for direct messages.
        if (!transaction { GroupChatSwitch.load() }) return 0
        return transaction {
            requireActiveMembership(memberId = caller, forUpdate = false)
            val blocked = DirectMessageBlockStore.blockedBy(caller)
            var sum = 0
            for (membership in GroupChatStore.activeMembershipsOf(memberId = caller)) {
                sum += GroupChatStore.unreadCount(membership = membership, ignoredSenders = blocked)
                if (sum >= GroupChatRules.UNREAD_CAP) break
            }
            minOf(sum, GroupChatRules.UNREAD_CAP)
        }
    }

    // ---- plumbing ----

    /**
     * The common shape of every call: session, instance switch, rate limit (outside any transaction), then one transaction that starts with
     * `requireActiveMembership`. [lockAlso] is a second person whose `member` row is locked TOGETHER with the caller's, ordered by id.
     */
    private suspend fun <T> groupTx(
        write: Boolean,
        lockAlso: Uuid? = null,
        limit: ((Uuid) -> Boolean)? = null,
        block: (CurrentMember, LocalDateTime) -> T,
    ): T {
        val current = resolveCurrentMember(call)
        val caller = current.memberId
        if (!transaction { GroupChatSwitch.load() }) throw GroupChatDisabledException()
        if (limit != null && !limit(caller)) throw RateLimitedException()
        return transaction {
            val twoMembers = lockAlso != null && lockAlso != caller
            if (twoMembers) lockedMemberStatuses(listOf(caller, checkNotNull(lockAlso)))
            requireActiveMembership(memberId = caller, forUpdate = write && !twoMembers)
            block(current, DbClock.nowLocalDateTime())
        }
    }

    /** V1.9.382 -- the live signal to every open member of [groupId] (read inside the transaction, signalled after the commit). */
    private fun notifyGroupInTx(groupId: Uuid) = MessagingEventTrigger.onMembersChangedInTx(GroupChatStore.activeMemberIds(groupId))

    /** Loads a PENDING invitation under the lock of its group; every failure (unknown, answered, dissolved group) is the same exception. */
    private fun lockedPendingInvitation(id: Uuid): Pair<InvitationRow, GroupRow> {
        val first = GroupChatStore.findInvitation(id) ?: throw GroupChatInvitationUnavailableException()
        val group = GroupChatStore.lockGroup(first.groupId) ?: throw GroupChatInvitationUnavailableException()
        val invitation = GroupChatStore.findInvitation(id) ?: throw GroupChatInvitationUnavailableException()
        if (invitation.status != INVITATION_PENDING || group.dissolvedAt != null) throw GroupChatInvitationUnavailableException()
        return invitation to group
    }

    private fun parseGroupId(raw: String): Uuid = runCatching { Uuid.parse(raw) }.getOrElse { throw GroupChatUnavailableException() }

    private fun parseGroupMemberId(raw: String): Uuid = runCatching { Uuid.parse(raw) }.getOrElse { throw GroupChatUnavailableException() }

    private fun parseInvitationId(raw: String): Uuid =
        runCatching { Uuid.parse(raw) }.getOrElse { throw GroupChatInvitationUnavailableException() }

    private fun namesOf(ids: Collection<Uuid>): Map<Uuid, String> {
        if (ids.isEmpty()) return emptyMap()
        return MemberTable
            .selectAll()
            .where { MemberTable.id inList ids.toSet() }
            .associate { it[MemberTable.id] to it[MemberTable.displayName] }
    }

    private fun summaryOf(
        group: GroupRow,
        membership: MembershipRow,
        blocked: Set<Uuid>,
    ): ChatGroupSummaryDto =
        ChatGroupSummaryDto(
            id = group.id.toString(),
            name = group.name,
            myRole = membership.groupRole,
            memberCount = GroupChatStore.countActiveMembers(group.id),
            unreadCount = GroupChatStore.unreadCount(membership = membership, ignoredSenders = blocked),
            lastActivityAt = GroupChatStore.lastActivity(groupId = group.id, since = membership.joinedAt) ?: membership.joinedAt,
            muted = membership.muted,
        )

    private fun invitationDto(
        row: InvitationRow,
        group: GroupRow,
    ): ChatGroupInvitationDto {
        val names = namesOf(listOf(row.inviterId, row.inviteeId))
        return ChatGroupInvitationDto(
            id = row.id.toString(),
            groupId = group.id.toString(),
            groupName = group.name,
            inviterDisplayName = names[row.inviterId].orEmpty(),
            inviteeDisplayName = names[row.inviteeId].orEmpty(),
            createdAt = row.createdAt,
        )
    }

    private fun toMessageDtos(
        rows: List<MessageRow>,
        caller: Uuid,
        blocked: Set<Uuid>,
    ): List<ChatGroupMessageDto> {
        val names = namesOf(rows.flatMap { listOfNotNull(it.senderId, it.subjectMemberId) })
        return rows.map { row ->
            val visibility =
                when {
                    row.kind == ChatGroupMessageKind.SYSTEM -> ChatGroupMessageVisibility.VISIBLE
                    row.redaction != null -> visibilityOf(row.redaction)
                    row.senderId in blocked -> ChatGroupMessageVisibility.BLOCKED_BY_ME
                    else -> ChatGroupMessageVisibility.VISIBLE
                }
            ChatGroupMessageDto(
                id = row.id.toString(),
                kind = row.kind,
                systemEvent = row.systemEvent,
                subjectMemberId = row.subjectMemberId?.toString(),
                subjectDisplayName = row.subjectMemberId?.let { names[it] },
                senderId = row.senderId?.toString(),
                senderDisplayName = row.senderId?.let { names[it] },
                body = if (row.kind == ChatGroupMessageKind.TEXT && visibility == ChatGroupMessageVisibility.VISIBLE) row.body else null,
                visibility = visibility,
                sentAt = row.sentAt,
                mine = row.senderId == caller,
            )
        }
    }
}
