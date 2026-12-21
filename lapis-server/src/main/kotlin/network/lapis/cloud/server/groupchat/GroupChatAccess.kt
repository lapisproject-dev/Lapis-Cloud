package network.lapis.cloud.server.groupchat

import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import kotlin.uuid.Uuid

internal data class ActiveMembership(
    val group: GroupRow,
    val membership: MembershipRow,
)

/**
 * V1.9.380 -- THE read predicate of the group chats: the group exists and is not dissolved AND the caller has an OPEN membership in it. It knows
 * NO role and no privileged access of any kind (a tripwire test pins that): nobody reads a group they are not in -- not the board, not an admin.
 * Every failure is the same [GroupChatUnavailableException], so an unknown, foreign, dissolved or left group cannot be told apart.
 */
internal object GroupChatAccess {
    /**
     * [lockGroup] takes the row lock on the group first (every writing call; reads pass `false`). Inside a transaction. The caller's `member` row
     * must already be locked by the caller when [lockGroup] is `true` (lock order, see [GroupChatStore]).
     */
    fun activeMembershipOrUnavailable(
        groupId: Uuid,
        memberId: Uuid,
        lockGroup: Boolean,
    ): ActiveMembership {
        val group =
            (if (lockGroup) GroupChatStore.lockGroup(groupId) else GroupChatStore.findGroup(groupId))
                ?: throw GroupChatUnavailableException()
        if (group.dissolvedAt != null) throw GroupChatUnavailableException()
        val membership = GroupChatStore.activeMembership(groupId = groupId, memberId = memberId) ?: throw GroupChatUnavailableException()
        return ActiveMembership(group = group, membership = membership)
    }
}
