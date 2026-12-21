package network.lapis.cloud.server.groupchat

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.domain.ChatGroupSystemEvent
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.temporal.ChronoUnit
import kotlin.uuid.Uuid

/** One microsecond later: keeps the system messages of ONE action in a stable order (the page order is `sent_at`, then id). */
internal fun LocalDateTime.plusMicro(count: Long = 1): LocalDateTime =
    toJavaLocalDateTime().plus(count, ChronoUnit.MICROS).toKotlinLocalDateTime()

/**
 * V1.9.380 -- leaving, being removed, and the dissolution of a group, including the hand-over of the ownership. Shared by the service and by the
 * DSGVO erasure. Every function runs inside a `transaction {}` and REQUIRES that the caller already holds the row lock on the group
 * ([GroupChatStore.lockGroup]); it writes the audit entry last.
 */
internal object GroupChatMembership {
    /**
     * Closes the OPEN membership of [memberId] with [reason] (`LEFT`, `REMOVED` or `ERASED`) and writes the system message. If the person was the
     * OWNER, the longest-serving other member whose status is `ACTIVE` becomes OWNER (system message plus audit entry); without such a person the
     * group is dissolved. Returns `false` if the person had no open membership.
     */
    fun leaveInTx(
        groupId: Uuid,
        memberId: Uuid,
        reason: String,
        now: LocalDateTime,
    ): Boolean {
        val membership = GroupChatStore.activeMembership(groupId = groupId, memberId = memberId) ?: return false
        GroupChatStore.closeMembership(id = membership.id, now = now, reason = reason)
        val event = if (reason == LEFT_REMOVED) ChatGroupSystemEvent.REMOVED else ChatGroupSystemEvent.LEFT
        GroupChatStore.insertSystem(groupId = groupId, event = event, subjectMemberId = memberId, now = now)
        if (membership.groupRole != ChatGroupRole.OWNER) return true
        val successor = GroupChatStore.activeMembers(groupId).firstOrNull { isActiveOrganizationMember(it.memberId) }
        if (successor == null) {
            dissolveInTx(groupId = groupId, actorMemberId = memberId, now = now)
        } else {
            GroupChatStore.setRole(membershipId = successor.id, role = ChatGroupRole.OWNER)
            GroupChatStore.insertSystem(
                groupId = groupId,
                event = ChatGroupSystemEvent.OWNER_TRANSFERRED,
                subjectMemberId = successor.memberId,
                now = now.plusMicro(),
            )
            GroupChatAudit.record(
                actorMemberId = memberId,
                groupId = groupId,
                action = AuditAction.UPDATE,
                snapshot = "{\"ownerChanged\":true,\"newOwnerId\":\"${successor.memberId}\"}",
                now = now,
            )
        }
        return true
    }

    /** Dissolves the group: every open membership closes with `DISSOLVED`, pending invitations are withdrawn. The data is purged after 30 days. */
    fun dissolveInTx(
        groupId: Uuid,
        actorMemberId: Uuid?,
        now: LocalDateTime,
    ) {
        GroupChatStore.markDissolved(id = groupId, now = now)
        val closed = GroupChatStore.closeAllMemberships(groupId = groupId, now = now, reason = LEFT_DISSOLVED)
        val withdrawn = GroupChatStore.withdrawAllPendingOfGroup(groupId = groupId, now = now)
        GroupChatAudit.record(
            actorMemberId = actorMemberId,
            groupId = groupId,
            action = AuditAction.VOID,
            snapshot = "{\"dissolved\":true,\"membersClosed\":$closed,\"invitationsWithdrawn\":$withdrawn}",
            now = now,
        )
    }

    private fun isActiveOrganizationMember(memberId: Uuid): Boolean {
        val row = MemberTable.selectAll().where { MemberTable.id eq memberId }.singleOrNull() ?: return false
        return row[MemberTable.status] == MemberStatus.ACTIVE && row[MemberTable.anonymizedAt] == null
    }
}
