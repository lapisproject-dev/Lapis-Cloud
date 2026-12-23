package network.lapis.cloud.server.groupchat

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.forMemberUpdate
import network.lapis.cloud.server.db.generated.ChatGroupInvitationTable
import network.lapis.cloud.server.db.generated.ChatGroupMemberTable
import network.lapis.cloud.server.db.generated.ChatGroupMessageTable
import network.lapis.cloud.server.db.generated.ChatGroupReportTable
import network.lapis.cloud.server.db.generated.ChatGroupTable
import network.lapis.cloud.server.db.generated.DirectMessageBlockTable
import network.lapis.cloud.server.db.generated.DirectMessageTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.shared.domain.ChatGroupMessageKind
import network.lapis.cloud.shared.domain.ChatGroupMessageVisibility
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSystemEvent
import network.lapis.cloud.shared.domain.GroupChatRules
import network.lapis.cloud.shared.domain.MemberStatusSets
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

internal data class GroupRow(
    val id: Uuid,
    val name: String,
    val createdBy: Uuid,
    val createdAt: LocalDateTime,
    val dissolvedAt: LocalDateTime?,
)

internal data class MembershipRow(
    val id: Uuid,
    val groupId: Uuid,
    val memberId: Uuid,
    val groupRole: ChatGroupRole,
    val joinedAt: LocalDateTime,
    val leftAt: LocalDateTime?,
    val leftReason: String?,
    val lastReadMessageId: Uuid?,
    val lastReadSentAt: LocalDateTime?,
    val muted: Boolean,
)

internal data class MessageRow(
    val id: Uuid,
    val groupId: Uuid,
    val senderId: Uuid?,
    val kind: ChatGroupMessageKind,
    val systemEvent: ChatGroupSystemEvent?,
    val subjectMemberId: Uuid?,
    val body: String,
    val sentAt: LocalDateTime,
    val redactedAt: LocalDateTime?,
    val redaction: String?,
)

internal data class InvitationRow(
    val id: Uuid,
    val groupId: Uuid,
    val inviterId: Uuid,
    val inviteeId: Uuid,
    val createdAt: LocalDateTime,
    val respondedAt: LocalDateTime?,
    val status: String,
)

internal data class ReportRow(
    val id: Uuid,
    val messageId: Uuid,
    val groupId: Uuid,
    val messageSenderId: Uuid?,
    val messageSentAt: LocalDateTime,
    /** The reported message's text (empty once it was retracted, hidden or erased). */
    val messageBody: String,
    val messageRedaction: String?,
    val reporterId: Uuid,
    val reason: ChatGroupReportReason,
    val escalatedToBoard: Boolean,
    val createdAt: LocalDateTime,
    val resolvedAt: LocalDateTime?,
)

internal const val REDACTION_RETRACTED = "RETRACTED"
internal const val REDACTION_MODERATED = "MODERATED"
internal const val REDACTION_ERASED = "ERASED"

internal const val INVITATION_PENDING = "PENDING"
internal const val INVITATION_ACCEPTED = "ACCEPTED"
internal const val INVITATION_DECLINED = "DECLINED"
internal const val INVITATION_WITHDRAWN = "WITHDRAWN"

internal const val LEFT_LEFT = "LEFT"
internal const val LEFT_REMOVED = "REMOVED"
internal const val LEFT_ERASED = "ERASED"
internal const val LEFT_DISSOLVED = "DISSOLVED"

/**
 * V1.9.380 -- the ONLY reader and writer of the five group chat tables `chat_group`, `chat_group_member`, `chat_group_invitation`,
 * `chat_group_message` and `chat_group_report` (a tripwire test enforces it; the DSGVO contributor only DECLARES them as covered tables).
 * Contains no authorization: the callers decide who may do what. Every function runs inside the caller's `transaction {}`.
 *
 * Lock order of the callers (see `docs/architecture/row-locks.adoc`): `member` row(s) (`forMemberUpdate`, two of them by id ascending),
 * then [lockGroup], then the member/invitation/message/report rows, the audit entry LAST.
 */
internal object GroupChatStore {
    // ---- groups ----

    fun insertGroup(
        id: Uuid,
        name: String,
        createdBy: Uuid,
        now: LocalDateTime,
    ) {
        ChatGroupTable.insert {
            it[ChatGroupTable.id] = id
            it[ChatGroupTable.name] = name
            it[ChatGroupTable.createdBy] = createdBy
            it[createdAt] = now
        }
    }

    fun findGroup(id: Uuid): GroupRow? =
        ChatGroupTable
            .selectAll()
            .where { ChatGroupTable.id eq id }
            .singleOrNull()
            ?.toGroup()

    /** Locks the group row (`FOR (NO KEY) UPDATE`); `null` if it does not exist. */
    fun lockGroup(id: Uuid): GroupRow? =
        ChatGroupTable
            .selectAll()
            .where { ChatGroupTable.id eq id }
            .forMemberUpdate()
            .singleOrNull()
            ?.toGroup()

    fun markDissolved(
        id: Uuid,
        now: LocalDateTime,
    ) {
        ChatGroupTable.update({ ChatGroupTable.id eq id }) { it[dissolvedAt] = now }
    }

    /** Number of not dissolved groups [memberId] currently owns. */
    fun countOwnedActiveGroups(memberId: Uuid): Int =
        ChatGroupMemberTable
            .join(ChatGroupTable, JoinType.INNER, ChatGroupMemberTable.groupId, ChatGroupTable.id)
            .select(ChatGroupMemberTable.id)
            .where {
                (ChatGroupMemberTable.memberId eq memberId) and
                    (ChatGroupMemberTable.groupRole eq ChatGroupRole.OWNER.name) and
                    ChatGroupMemberTable.leftAt.isNull() and
                    ChatGroupTable.dissolvedAt.isNull()
            }.count()
            .toInt()

    fun groupIdsDissolvedBefore(
        cutoff: LocalDateTime,
        limit: Int,
    ): List<Uuid> =
        ChatGroupTable
            .select(ChatGroupTable.id)
            .where { ChatGroupTable.dissolvedAt.isNotNull() and (ChatGroupTable.dissolvedAt less cutoff) }
            .orderBy(ChatGroupTable.dissolvedAt to SortOrder.ASC, ChatGroupTable.id to SortOrder.ASC)
            .limit(limit)
            .map { it[ChatGroupTable.id] }

    /** Deletes the whole group with every dependent row, children first (report, member pointer, invitation, message, group). Returns the message count. */
    fun purgeGroup(groupId: Uuid): Int {
        val messageIds = ChatGroupMessageTable.select(ChatGroupMessageTable.id).where { ChatGroupMessageTable.groupId eq groupId }
        ChatGroupReportTable.deleteWhere { ChatGroupReportTable.messageId inSubQuery messageIds }
        // The read pointer of a membership references a message: the membership rows go before the messages.
        ChatGroupMemberTable.deleteWhere { ChatGroupMemberTable.groupId eq groupId }
        ChatGroupInvitationTable.deleteWhere { ChatGroupInvitationTable.groupId eq groupId }
        val messages = ChatGroupMessageTable.deleteWhere { ChatGroupMessageTable.groupId eq groupId }
        ChatGroupTable.deleteWhere { ChatGroupTable.id eq groupId }
        return messages
    }

    // ---- memberships ----

    fun insertMembership(
        groupId: Uuid,
        memberId: Uuid,
        role: ChatGroupRole,
        now: LocalDateTime,
    ): Uuid {
        val id = Uuid.random()
        ChatGroupMemberTable.insert {
            it[ChatGroupMemberTable.id] = id
            it[ChatGroupMemberTable.groupId] = groupId
            it[ChatGroupMemberTable.memberId] = memberId
            it[groupRole] = role.name
            it[joinedAt] = now
            it[activeGroupId] = groupId
        }
        return id
    }

    /** The OPEN membership of [memberId] in [groupId], `null` if there is none. */
    fun activeMembership(
        groupId: Uuid,
        memberId: Uuid,
    ): MembershipRow? =
        ChatGroupMemberTable
            .selectAll()
            .where {
                (ChatGroupMemberTable.groupId eq groupId) and (ChatGroupMemberTable.memberId eq memberId) and
                    ChatGroupMemberTable.leftAt.isNull()
            }.singleOrNull()
            ?.toMembership()

    /** The most recent membership row (open or closed) of [memberId] in [groupId]. */
    fun latestMembership(
        groupId: Uuid,
        memberId: Uuid,
    ): MembershipRow? =
        ChatGroupMemberTable
            .selectAll()
            .where { (ChatGroupMemberTable.groupId eq groupId) and (ChatGroupMemberTable.memberId eq memberId) }
            .orderBy(ChatGroupMemberTable.joinedAt to SortOrder.DESC, ChatGroupMemberTable.id to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.toMembership()

    /** Open memberships of the group, oldest joining first. */
    fun activeMembers(groupId: Uuid): List<MembershipRow> =
        ChatGroupMemberTable
            .selectAll()
            .where { (ChatGroupMemberTable.groupId eq groupId) and ChatGroupMemberTable.leftAt.isNull() }
            .orderBy(ChatGroupMemberTable.joinedAt to SortOrder.ASC, ChatGroupMemberTable.id to SortOrder.ASC)
            .map { it.toMembership() }

    /** V1.9.382 -- the member ids of the open memberships (read only; the live signal's audience). */
    fun activeMemberIds(groupId: Uuid): List<Uuid> =
        ChatGroupMemberTable
            .select(ChatGroupMemberTable.memberId)
            .where { (ChatGroupMemberTable.groupId eq groupId) and ChatGroupMemberTable.leftAt.isNull() }
            .map { it[ChatGroupMemberTable.memberId] }

    /**
     * V1.9.384 -- who gets a push for a new TEXT message of [senderId] in [groupId]: open membership in a group that is not dissolved, not
     * muted, not the sender, member status in ORGANIZATION_MEMBER, not anonymized, and NOT having blocked the sender (the block is one-way in
     * groups, as for unread counts). Ids only, ordered, capped at MAX_MEMBERS. Read only; two bounded statements.
     */
    fun pushRecipientIds(
        groupId: Uuid,
        senderId: Uuid,
    ): List<Uuid> {
        val candidates =
            ChatGroupMemberTable
                .join(ChatGroupTable, JoinType.INNER, ChatGroupMemberTable.groupId, ChatGroupTable.id)
                .join(MemberTable, JoinType.INNER, ChatGroupMemberTable.memberId, MemberTable.id)
                .select(ChatGroupMemberTable.memberId)
                .where {
                    (ChatGroupMemberTable.groupId eq groupId) and ChatGroupMemberTable.leftAt.isNull() and
                        ChatGroupTable.dissolvedAt.isNull() and (ChatGroupMemberTable.muted eq false) and
                        (ChatGroupMemberTable.memberId neq senderId) and
                        (MemberTable.status inList MemberStatusSets.ORGANIZATION_MEMBER) and MemberTable.anonymizedAt.isNull()
                }.orderBy(ChatGroupMemberTable.memberId to SortOrder.ASC)
                .limit(GroupChatRules.MAX_MEMBERS)
                .map { it[ChatGroupMemberTable.memberId] }
        if (candidates.isEmpty()) return candidates
        val blockers =
            DirectMessageBlockTable
                .select(DirectMessageBlockTable.blockerMemberId)
                .where {
                    (DirectMessageBlockTable.blockedMemberId eq senderId) and (DirectMessageBlockTable.blockerMemberId inList candidates)
                }.map { it[DirectMessageBlockTable.blockerMemberId] }
                .toSet()
        return candidates.filterNot { it in blockers }
    }

    /**
     * V1.9.382 -- the OWNER and MODERATOR ids of the group (who may see its reports), without [excluding]: the sender of a reported message never
     * sees the report, so a signal to them would reveal that one exists.
     */
    fun leadershipIds(
        groupId: Uuid,
        excluding: Uuid? = null,
    ): List<Uuid> =
        activeMembers(groupId)
            .filter { it.groupRole == ChatGroupRole.OWNER || it.groupRole == ChatGroupRole.MODERATOR }
            .map { it.memberId }
            .filter { it != excluding }

    fun countActiveMembers(groupId: Uuid): Int =
        ChatGroupMemberTable
            .select(ChatGroupMemberTable.id)
            .where { (ChatGroupMemberTable.groupId eq groupId) and ChatGroupMemberTable.leftAt.isNull() }
            .count()
            .toInt()

    /**
     * Open memberships of [memberId] in groups that are not dissolved, oldest joining first, at most [limit] (the cap sits at the source,
     * so even a restored over-limit state never yields an unbounded list).
     */
    fun activeMembershipsOf(
        memberId: Uuid,
        limit: Int = GroupChatRules.MAX_ACTIVE_MEMBERSHIPS,
    ): List<MembershipRow> =
        ChatGroupMemberTable
            .join(ChatGroupTable, JoinType.INNER, ChatGroupMemberTable.groupId, ChatGroupTable.id)
            .selectAll()
            .where {
                (ChatGroupMemberTable.memberId eq memberId) and ChatGroupMemberTable.leftAt.isNull() and
                    ChatGroupTable.dissolvedAt.isNull()
            }.orderBy(ChatGroupMemberTable.joinedAt to SortOrder.ASC, ChatGroupMemberTable.groupId to SortOrder.ASC)
            .limit(limit)
            .map { it.toMembership() }

    /** Same predicate as [activeMembershipsOf] (dissolved groups do not count), but only the number. */
    fun countActiveMembershipsOf(memberId: Uuid): Int =
        ChatGroupMemberTable
            .join(ChatGroupTable, JoinType.INNER, ChatGroupMemberTable.groupId, ChatGroupTable.id)
            .select(ChatGroupMemberTable.id)
            .where {
                (ChatGroupMemberTable.memberId eq memberId) and ChatGroupMemberTable.leftAt.isNull() and
                    ChatGroupTable.dissolvedAt.isNull()
            }.count()
            .toInt()

    /** Open memberships of [memberId] in ANY group (used by the erasure, which must leave dissolved-not-yet-purged ones alone: they are closed). */
    fun openMembershipsOf(memberId: Uuid): List<MembershipRow> =
        ChatGroupMemberTable
            .selectAll()
            .where { (ChatGroupMemberTable.memberId eq memberId) and ChatGroupMemberTable.leftAt.isNull() }
            .orderBy(ChatGroupMemberTable.groupId to SortOrder.ASC)
            .map { it.toMembership() }

    fun closeMembership(
        id: Uuid,
        now: LocalDateTime,
        reason: String,
    ) {
        ChatGroupMemberTable.update({ ChatGroupMemberTable.id eq id }) {
            it[leftAt] = now
            it[leftReason] = reason
            it[activeGroupId] = null
        }
    }

    /** Closes every open membership of the group with [reason]; returns how many were open. */
    fun closeAllMemberships(
        groupId: Uuid,
        now: LocalDateTime,
        reason: String,
    ): Int =
        ChatGroupMemberTable.update({ (ChatGroupMemberTable.groupId eq groupId) and ChatGroupMemberTable.leftAt.isNull() }) {
            it[leftAt] = now
            it[leftReason] = reason
            it[activeGroupId] = null
        }

    fun setRole(
        membershipId: Uuid,
        role: ChatGroupRole,
    ) {
        ChatGroupMemberTable.update({ ChatGroupMemberTable.id eq membershipId }) { it[groupRole] = role.name }
    }

    fun setMuted(
        membershipId: Uuid,
        muted: Boolean,
    ) {
        ChatGroupMemberTable.update({ ChatGroupMemberTable.id eq membershipId }) { it[ChatGroupMemberTable.muted] = muted }
    }

    /**
     * Moves the read pointer to ([sentAt], [messageId]) only if that is strictly newer than the stored one (decided by the database, with
     * the same ordering as the message pages). Returns whether the pointer moved.
     */
    fun advanceReadPointer(
        membershipId: Uuid,
        messageId: Uuid,
        sentAt: LocalDateTime,
    ): Boolean =
        ChatGroupMemberTable.update(
            {
                (ChatGroupMemberTable.id eq membershipId) and
                    (
                        ChatGroupMemberTable.lastReadSentAt.isNull() or
                            (ChatGroupMemberTable.lastReadSentAt less sentAt) or
                            (
                                (ChatGroupMemberTable.lastReadSentAt eq sentAt) and
                                    (ChatGroupMemberTable.lastReadMessageId less messageId)
                            )
                    )
            },
        ) {
            it[lastReadMessageId] = messageId
            it[lastReadSentAt] = sentAt
        } > 0

    // ---- messages ----

    fun insertText(
        groupId: Uuid,
        senderId: Uuid,
        body: String,
        now: LocalDateTime,
    ): Uuid {
        val id = Uuid.random()
        ChatGroupMessageTable.insert {
            it[ChatGroupMessageTable.id] = id
            it[ChatGroupMessageTable.groupId] = groupId
            it[ChatGroupMessageTable.senderId] = senderId
            it[kind] = ChatGroupMessageKind.TEXT.name
            it[ChatGroupMessageTable.body] = body
            it[sentAt] = now
        }
        return id
    }

    fun insertSystem(
        groupId: Uuid,
        event: ChatGroupSystemEvent,
        subjectMemberId: Uuid,
        now: LocalDateTime,
    ): Uuid {
        val id = Uuid.random()
        ChatGroupMessageTable.insert {
            it[ChatGroupMessageTable.id] = id
            it[ChatGroupMessageTable.groupId] = groupId
            it[kind] = ChatGroupMessageKind.SYSTEM.name
            it[systemEvent] = event.name
            it[ChatGroupMessageTable.subjectMemberId] = subjectMemberId
            it[body] = ""
            it[sentAt] = now
        }
        return id
    }

    fun findMessage(
        groupId: Uuid,
        messageId: Uuid,
    ): MessageRow? =
        ChatGroupMessageTable
            .selectAll()
            .where { (ChatGroupMessageTable.id eq messageId) and (ChatGroupMessageTable.groupId eq groupId) }
            .singleOrNull()
            ?.toMessage()

    /**
     * One page, newest first: messages sent at or after [since] (the joining of the caller), strictly before the keyset cursor
     * ([beforeSentAt], [beforeId]) when given. Returns at most [limit] rows (the caller asks for one more to detect a next page).
     */
    fun messagePage(
        groupId: Uuid,
        since: LocalDateTime,
        beforeSentAt: LocalDateTime?,
        beforeId: Uuid?,
        limit: Int,
    ): List<MessageRow> =
        ChatGroupMessageTable
            .selectAll()
            .where {
                var condition: Op<Boolean> = (ChatGroupMessageTable.groupId eq groupId) and (ChatGroupMessageTable.sentAt greaterEq since)
                if (beforeSentAt != null && beforeId != null) {
                    condition = condition and
                        (
                            (ChatGroupMessageTable.sentAt less beforeSentAt) or
                                ((ChatGroupMessageTable.sentAt eq beforeSentAt) and (ChatGroupMessageTable.id less beforeId))
                        )
                }
                condition
            }.orderBy(ChatGroupMessageTable.sentAt to SortOrder.DESC, ChatGroupMessageTable.id to SortOrder.DESC)
            .limit(limit)
            .map { it.toMessage() }

    /** The unread TEXT messages of [membership] (not its own, not retracted or hidden, not from [ignoredSenders]), counted up to [GroupChatRules.UNREAD_CAP]. */
    fun unreadCount(
        membership: MembershipRow,
        ignoredSenders: Set<Uuid>,
    ): Int {
        val pointerSentAt = membership.lastReadSentAt
        val pointerId = membership.lastReadMessageId
        return ChatGroupMessageTable
            .select(ChatGroupMessageTable.id)
            .where {
                var condition: Op<Boolean> =
                    (ChatGroupMessageTable.groupId eq membership.groupId) and
                        (ChatGroupMessageTable.kind eq ChatGroupMessageKind.TEXT.name) and
                        ChatGroupMessageTable.redactedAt.isNull() and
                        (ChatGroupMessageTable.sentAt greaterEq membership.joinedAt) and
                        (ChatGroupMessageTable.senderId neqOrNull membership.memberId)
                if (ignoredSenders.isNotEmpty()) {
                    condition = condition and (ChatGroupMessageTable.senderId notInList ignoredSenders)
                }
                if (pointerSentAt != null && pointerId != null) {
                    condition = condition and
                        (
                            (ChatGroupMessageTable.sentAt greater pointerSentAt) or
                                ((ChatGroupMessageTable.sentAt eq pointerSentAt) and (ChatGroupMessageTable.id greater pointerId))
                        )
                }
                condition
            }.limit(GroupChatRules.UNREAD_CAP)
            .count()
            .toInt()
    }

    /** Latest message instant of the group since [since]; `null` if there is none. */
    fun lastActivity(
        groupId: Uuid,
        since: LocalDateTime,
    ): LocalDateTime? =
        ChatGroupMessageTable
            .select(ChatGroupMessageTable.sentAt)
            .where { (ChatGroupMessageTable.groupId eq groupId) and (ChatGroupMessageTable.sentAt greaterEq since) }
            .orderBy(ChatGroupMessageTable.sentAt to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.get(ChatGroupMessageTable.sentAt)

    /** Empties a TEXT message (retracted, hidden or erased). Returns whether a row changed (a message that is already redacted is left alone). */
    fun redact(
        messageId: Uuid,
        redaction: String,
        now: LocalDateTime,
    ): Boolean =
        ChatGroupMessageTable.update({ (ChatGroupMessageTable.id eq messageId) and ChatGroupMessageTable.redactedAt.isNull() }) {
            it[body] = ""
            it[redactedAt] = now
            it[ChatGroupMessageTable.redaction] = redaction
        } > 0

    /** Empties every TEXT message [memberId] sent (erasure, hard-delete mode). Returns the count. */
    fun eraseTextMessagesOf(
        memberId: Uuid,
        now: LocalDateTime,
    ): Int =
        ChatGroupMessageTable.update(
            {
                (ChatGroupMessageTable.senderId eq memberId) and
                    (ChatGroupMessageTable.kind eq ChatGroupMessageKind.TEXT.name) and
                    ChatGroupMessageTable.redactedAt.isNull()
            },
        ) {
            it[body] = ""
            it[redactedAt] = now
            it[redaction] = REDACTION_ERASED
        }

    // ---- invitations ----

    fun findInvitation(id: Uuid): InvitationRow? =
        ChatGroupInvitationTable
            .selectAll()
            .where { ChatGroupInvitationTable.id eq id }
            .singleOrNull()
            ?.toInvitation()

    fun pendingInvitation(
        groupId: Uuid,
        inviteeId: Uuid,
    ): InvitationRow? =
        ChatGroupInvitationTable
            .selectAll()
            .where { (ChatGroupInvitationTable.pendingGroupId eq groupId) and (ChatGroupInvitationTable.inviteeId eq inviteeId) }
            .singleOrNull()
            ?.toInvitation()

    fun countPendingInvitations(groupId: Uuid): Int =
        ChatGroupInvitationTable
            .select(ChatGroupInvitationTable.id)
            .where { ChatGroupInvitationTable.pendingGroupId eq groupId }
            .count()
            .toInt()

    /** Inserts a PENDING invitation under a savepoint; `null` if one is already pending for the same person and group (unique violation). */
    fun insertPendingInvitation(
        groupId: Uuid,
        inviterId: Uuid,
        inviteeId: Uuid,
        now: LocalDateTime,
    ): Uuid? {
        val id = Uuid.random()
        return try {
            withSavepoint(name = "chat_group_invitation_insert") {
                ChatGroupInvitationTable.insert {
                    it[ChatGroupInvitationTable.id] = id
                    it[ChatGroupInvitationTable.groupId] = groupId
                    it[ChatGroupInvitationTable.inviterId] = inviterId
                    it[ChatGroupInvitationTable.inviteeId] = inviteeId
                    it[createdAt] = now
                    it[status] = INVITATION_PENDING
                    it[pendingGroupId] = groupId
                }
            }
            id
        } catch (e: Exception) {
            if (!e.isUniqueViolation()) throw e
            null
        }
    }

    fun pendingInvitationsOfInvitee(inviteeId: Uuid): List<InvitationRow> =
        ChatGroupInvitationTable
            .selectAll()
            .where { (ChatGroupInvitationTable.inviteeId eq inviteeId) and ChatGroupInvitationTable.pendingGroupId.isNotNull() }
            .orderBy(ChatGroupInvitationTable.createdAt to SortOrder.DESC, ChatGroupInvitationTable.id to SortOrder.ASC)
            .limit(100)
            .map { it.toInvitation() }

    fun pendingInvitationsOfGroup(groupId: Uuid): List<InvitationRow> =
        ChatGroupInvitationTable
            .selectAll()
            .where { ChatGroupInvitationTable.pendingGroupId eq groupId }
            .orderBy(ChatGroupInvitationTable.createdAt to SortOrder.DESC, ChatGroupInvitationTable.id to SortOrder.ASC)
            .limit(GroupChatRules.MAX_MEMBERS)
            .map { it.toInvitation() }

    /** Closes a PENDING invitation with [status] (`ACCEPTED`, `DECLINED` or `WITHDRAWN`). */
    fun respondToInvitation(
        id: Uuid,
        status: String,
        now: LocalDateTime,
    ) {
        ChatGroupInvitationTable.update({ (ChatGroupInvitationTable.id eq id) and ChatGroupInvitationTable.pendingGroupId.isNotNull() }) {
            it[ChatGroupInvitationTable.status] = status
            it[respondedAt] = now
            it[pendingGroupId] = null
        }
    }

    fun withdrawAllPendingOfGroup(
        groupId: Uuid,
        now: LocalDateTime,
    ): Int =
        ChatGroupInvitationTable.update({ ChatGroupInvitationTable.pendingGroupId eq groupId }) {
            it[status] = INVITATION_WITHDRAWN
            it[respondedAt] = now
            it[pendingGroupId] = null
        }

    /** Withdraws every PENDING invitation [memberId] sent or received (erasure). */
    fun withdrawAllPendingInvolving(
        memberId: Uuid,
        now: LocalDateTime,
    ): Int =
        ChatGroupInvitationTable.update(
            {
                ChatGroupInvitationTable.pendingGroupId.isNotNull() and
                    ((ChatGroupInvitationTable.inviterId eq memberId) or (ChatGroupInvitationTable.inviteeId eq memberId))
            },
        ) {
            it[status] = INVITATION_WITHDRAWN
            it[respondedAt] = now
            it[pendingGroupId] = null
        }

    // ---- reports ----

    /** Inserts a report under a savepoint; `false` if this reporter already reported this message. */
    fun insertReport(
        messageId: Uuid,
        reporterId: Uuid,
        reason: ChatGroupReportReason,
        escalated: Boolean,
        now: LocalDateTime,
    ): Boolean =
        try {
            withSavepoint(name = "chat_group_report_insert") {
                ChatGroupReportTable.insert {
                    it[id] = Uuid.random()
                    it[ChatGroupReportTable.messageId] = messageId
                    it[ChatGroupReportTable.reporterId] = reporterId
                    it[ChatGroupReportTable.reason] = reason.name
                    it[escalatedToBoard] = escalated
                    it[createdAt] = now
                }
            }
            true
        } catch (e: Exception) {
            if (!e.isUniqueViolation()) throw e
            false
        }

    /** Open reports of the messages of [groupId] sent at or after [since] (the reader's joining), oldest first. */
    fun openReportsOfGroup(
        groupId: Uuid,
        since: LocalDateTime,
    ): List<ReportRow> =
        ChatGroupReportTable
            .join(ChatGroupMessageTable, JoinType.INNER, ChatGroupReportTable.messageId, ChatGroupMessageTable.id)
            .selectAll()
            .where {
                (ChatGroupMessageTable.groupId eq groupId) and
                    ChatGroupReportTable.resolvedAt.isNull() and
                    (ChatGroupMessageTable.sentAt greaterEq since)
            }.orderBy(ChatGroupReportTable.createdAt to SortOrder.ASC, ChatGroupReportTable.id to SortOrder.ASC)
            .limit(200)
            .map { it.toReport() }

    /** Open reports that were escalated to the board, oldest first. */
    fun openEscalatedReports(): List<ReportRow> =
        ChatGroupReportTable
            .join(ChatGroupMessageTable, JoinType.INNER, ChatGroupReportTable.messageId, ChatGroupMessageTable.id)
            .selectAll()
            .where { ChatGroupReportTable.escalatedToBoard eq true and ChatGroupReportTable.resolvedAt.isNull() }
            .orderBy(ChatGroupReportTable.createdAt to SortOrder.ASC, ChatGroupReportTable.id to SortOrder.ASC)
            .limit(200)
            .map { it.toReport() }

    fun findReport(id: Uuid): ReportRow? =
        ChatGroupReportTable
            .join(ChatGroupMessageTable, JoinType.INNER, ChatGroupReportTable.messageId, ChatGroupMessageTable.id)
            .selectAll()
            .where { ChatGroupReportTable.id eq id }
            .singleOrNull()
            ?.toReport()

    /**
     * Open (unresolved) reports of [messageId]: none, only ordinary ones, or at least one escalated to the board. Uses `uq_chat_group_report`
     * (`message_id` leading). Call under the group lock. The freeze of a reported message is derived from this and stored nowhere: it ends
     * as soon as the LAST open report is resolved.
     */
    fun openReportState(messageId: Uuid): OpenReportState {
        val flags =
            ChatGroupReportTable
                .select(ChatGroupReportTable.escalatedToBoard)
                .where { (ChatGroupReportTable.messageId eq messageId) and ChatGroupReportTable.resolvedAt.isNull() }
                .map { it[ChatGroupReportTable.escalatedToBoard] }
        return when {
            flags.isEmpty() -> OpenReportState.NONE
            flags.any { it } -> OpenReportState.ESCALATED
            else -> OpenReportState.OPEN
        }
    }

    /** Marks an open report resolved. Returns whether it changed (a report that is already resolved is left alone). */
    fun resolveReport(
        id: Uuid,
        by: Uuid,
        now: LocalDateTime,
    ): Boolean =
        ChatGroupReportTable.update({ (ChatGroupReportTable.id eq id) and ChatGroupReportTable.resolvedAt.isNull() }) {
            it[resolvedAt] = now
            it[resolvedBy] = by
        } > 0

    /** Deletes the reports [memberId] filed (erasure). Returns the count. */
    fun deleteReportsFiledBy(memberId: Uuid): Int = ChatGroupReportTable.deleteWhere { ChatGroupReportTable.reporterId eq memberId }

    // ---- personal data access (export) ----

    fun membershipsForExport(memberId: Uuid): List<Pair<GroupRow, MembershipRow>> =
        ChatGroupMemberTable
            .join(ChatGroupTable, JoinType.INNER, ChatGroupMemberTable.groupId, ChatGroupTable.id)
            .selectAll()
            .where { ChatGroupMemberTable.memberId eq memberId }
            .orderBy(ChatGroupMemberTable.joinedAt to SortOrder.ASC, ChatGroupMemberTable.id to SortOrder.ASC)
            .map { it.toGroup() to it.toMembership() }

    fun ownTextMessagesForExport(memberId: Uuid): List<Pair<GroupRow, MessageRow>> =
        ChatGroupMessageTable
            .join(ChatGroupTable, JoinType.INNER, ChatGroupMessageTable.groupId, ChatGroupTable.id)
            .selectAll()
            .where { (ChatGroupMessageTable.senderId eq memberId) and (ChatGroupMessageTable.kind eq ChatGroupMessageKind.TEXT.name) }
            .orderBy(ChatGroupMessageTable.sentAt to SortOrder.ASC, ChatGroupMessageTable.id to SortOrder.ASC)
            .map { it.toGroup() to it.toMessage() }

    fun ownReportsForExport(memberId: Uuid): List<ReportRow> =
        ChatGroupReportTable
            .join(ChatGroupMessageTable, JoinType.INNER, ChatGroupReportTable.messageId, ChatGroupMessageTable.id)
            .selectAll()
            .where { ChatGroupReportTable.reporterId eq memberId }
            .orderBy(ChatGroupReportTable.createdAt to SortOrder.ASC, ChatGroupReportTable.id to SortOrder.ASC)
            .map { it.toReport() }

    fun invitationsForExport(memberId: Uuid): List<Pair<GroupRow, InvitationRow>> =
        ChatGroupInvitationTable
            .join(ChatGroupTable, JoinType.INNER, ChatGroupInvitationTable.groupId, ChatGroupTable.id)
            .selectAll()
            .where { (ChatGroupInvitationTable.inviterId eq memberId) or (ChatGroupInvitationTable.inviteeId eq memberId) }
            .orderBy(ChatGroupInvitationTable.createdAt to SortOrder.ASC, ChatGroupInvitationTable.id to SortOrder.ASC)
            .map { it.toGroup() to it.toInvitation() }

    fun groupsCreatedForExport(memberId: Uuid): List<GroupRow> =
        ChatGroupTable
            .selectAll()
            .where { ChatGroupTable.createdBy eq memberId }
            .orderBy(ChatGroupTable.createdAt to SortOrder.ASC, ChatGroupTable.id to SortOrder.ASC)
            .map { it.toGroup() }

    /** Does any direct message exist between the two, in either direction? (the "existing conversation" exception of the invitation rule) */
    fun hasDirectMessageBetween(
        a: Uuid,
        b: Uuid,
    ): Boolean =
        DirectMessageTable
            .select(DirectMessageTable.id)
            .where {
                ((DirectMessageTable.senderId eq a) and (DirectMessageTable.recipientId eq b)) or
                    ((DirectMessageTable.senderId eq b) and (DirectMessageTable.recipientId eq a))
            }.limit(1)
            .any()

    // ---- mapping ----

    private infix fun Column<Uuid?>.neqOrNull(other: Uuid): Op<Boolean> = this.isNull() or (this neq other)

    private fun ResultRow.toGroup() =
        GroupRow(
            id = this[ChatGroupTable.id],
            name = this[ChatGroupTable.name],
            createdBy = this[ChatGroupTable.createdBy],
            createdAt = this[ChatGroupTable.createdAt],
            dissolvedAt = this[ChatGroupTable.dissolvedAt],
        )

    private fun ResultRow.toMembership() =
        MembershipRow(
            id = this[ChatGroupMemberTable.id],
            groupId = this[ChatGroupMemberTable.groupId],
            memberId = this[ChatGroupMemberTable.memberId],
            groupRole = ChatGroupRole.valueOf(this[ChatGroupMemberTable.groupRole]),
            joinedAt = this[ChatGroupMemberTable.joinedAt],
            leftAt = this[ChatGroupMemberTable.leftAt],
            leftReason = this[ChatGroupMemberTable.leftReason],
            lastReadMessageId = this[ChatGroupMemberTable.lastReadMessageId],
            lastReadSentAt = this[ChatGroupMemberTable.lastReadSentAt],
            muted = this[ChatGroupMemberTable.muted],
        )

    private fun ResultRow.toMessage() =
        MessageRow(
            id = this[ChatGroupMessageTable.id],
            groupId = this[ChatGroupMessageTable.groupId],
            senderId = this[ChatGroupMessageTable.senderId],
            kind = ChatGroupMessageKind.valueOf(this[ChatGroupMessageTable.kind]),
            systemEvent = this[ChatGroupMessageTable.systemEvent]?.let { ChatGroupSystemEvent.valueOf(it) },
            subjectMemberId = this[ChatGroupMessageTable.subjectMemberId],
            body = this[ChatGroupMessageTable.body],
            sentAt = this[ChatGroupMessageTable.sentAt],
            redactedAt = this[ChatGroupMessageTable.redactedAt],
            redaction = this[ChatGroupMessageTable.redaction],
        )

    private fun ResultRow.toInvitation() =
        InvitationRow(
            id = this[ChatGroupInvitationTable.id],
            groupId = this[ChatGroupInvitationTable.groupId],
            inviterId = this[ChatGroupInvitationTable.inviterId],
            inviteeId = this[ChatGroupInvitationTable.inviteeId],
            createdAt = this[ChatGroupInvitationTable.createdAt],
            respondedAt = this[ChatGroupInvitationTable.respondedAt],
            status = this[ChatGroupInvitationTable.status],
        )

    private fun ResultRow.toReport() =
        ReportRow(
            id = this[ChatGroupReportTable.id],
            messageId = this[ChatGroupReportTable.messageId],
            groupId = this[ChatGroupMessageTable.groupId],
            messageSenderId = this[ChatGroupMessageTable.senderId],
            messageSentAt = this[ChatGroupMessageTable.sentAt],
            messageBody = this[ChatGroupMessageTable.body],
            messageRedaction = this[ChatGroupMessageTable.redaction],
            reporterId = this[ChatGroupReportTable.reporterId],
            reason = ChatGroupReportReason.valueOf(this[ChatGroupReportTable.reason]),
            escalatedToBoard = this[ChatGroupReportTable.escalatedToBoard],
            createdAt = this[ChatGroupReportTable.createdAt],
            resolvedAt = this[ChatGroupReportTable.resolvedAt],
        )
}

/** What the caller sees of a stored message: [ChatGroupMessageVisibility.VISIBLE] unless the row was retracted, hidden or erased. */
internal fun visibilityOf(redaction: String?): ChatGroupMessageVisibility =
    when (redaction) {
        null -> ChatGroupMessageVisibility.VISIBLE
        REDACTION_RETRACTED -> ChatGroupMessageVisibility.RETRACTED
        REDACTION_MODERATED -> ChatGroupMessageVisibility.MODERATED
        else -> ChatGroupMessageVisibility.ERASED
    }

/** Open reports of one message: none, only ordinary ones, or at least one escalated to the board. */
internal enum class OpenReportState { NONE, OPEN, ESCALATED }
