package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.ChatGroupDetailDto
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupMemberDto
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.rpc.DirectMessageRecipientUnavailableException

/**
 * The members of one group chat: every person with the ROLE AS A WORD, the actions the caller's own role allows, the open invitations
 * ("Offene Einladungen", leadership only) and the invitation search. A person who cannot be invited gets the same sentence for every reason.
 * Every rights decision is the server's; this panel only hides what would be refused.
 */
internal fun SimplePanel.groupMembersPanel(
    detail: ChatGroupDetailDto,
    pendingInvitations: List<ChatGroupInvitationDto>,
    rpc: GroupChatRpc,
    reload: () -> Unit,
) {
    val groupId = detail.id
    val me = detail.myRole
    val leads = me == ChatGroupRole.OWNER || me == ChatGroupRole.MODERATOR
    val list = vPanel(spacing = 4)
    detail.members.forEach { member -> memberRow(list, member, groupId, me, rpc, reload) }
    if (!leads) return
    div(tr("Offene Einladungen"), className = "fw-bold mt-2")
    pendingInvitations.forEach { invitation ->
        val row = hPanel(spacing = 8) { addCssClass("align-items-center") }
        row.untrustedSpan(invitation.inviteeDisplayName, className = "flex-grow-1")
        val withdraw = newActionButton(ActionIcon.CANCEL, tr("Zurückziehen"), ButtonStyle.OUTLINESECONDARY, small = true)
        withdraw.onClick {
            AppScope.launch {
                if (guarded { rpc.withdrawGroupInvitation(invitation.id) } != null) reload()
            }
        }
        row.add(withdraw)
    }
    val refusal = div(className = "text-muted small") { setAttribute("role", "status") }
    memberPersonSearch(
        search = { rpc.searchMembers(it) },
        hitLabel = tr("Einladen"),
        onPick = { hit ->
            AppScope.launch {
                refusal.content = ""
                val invited =
                    guardedCatching<DirectMessageRecipientUnavailableException, ChatGroupInvitationDto>(
                        onRefused = { refusal.content = tr("Diese Person kann nicht eingeladen werden.") },
                    ) { rpc.inviteToGroup(groupId, hit.memberId) }
                if (invited != null) reload()
            }
        },
    )
}

private fun memberRow(
    list: SimplePanel,
    member: ChatGroupMemberDto,
    groupId: String,
    me: ChatGroupRole,
    rpc: GroupChatRpc,
    reload: () -> Unit,
) {
    val row = list.vPanel(spacing = 2) { addCssClasses("border rounded p-2") }
    val line = row.hPanel(spacing = 8) { addCssClass("align-items-center") }
    line.untrustedSpan(member.displayName, className = "flex-grow-1")
    line.span(groupRoleLabel(member.role), className = "text-muted small")
    val host = row.simplePanel()
    val isMe = member.memberId == AppState.session?.memberId
    if (isMe) return
    val actions = line.hPanel(spacing = 6)

    fun act(
        icon: ActionIcon,
        label: String,
        needsConfirm: Boolean,
        run: suspend () -> Unit,
    ) {
        val button = newActionButton(icon, label, ButtonStyle.OUTLINESECONDARY, small = true)
        button.onClick {
            if (!needsConfirm) {
                AppScope.launch { run() }
                return@onClick
            }
            host.removeAll()
            host.inlineConfirm(
                question = tr("Möchten Sie diese Änderung wirklich durchführen?"),
                confirmLabel = label,
                icon = icon,
                onCancel = { host.removeAll() },
                onConfirm = { AppScope.launch { run() } },
            )
        }
        actions.add(button)
    }
    val target = member.memberId
    if (me == ChatGroupRole.OWNER && member.role == ChatGroupRole.MEMBER) {
        act(ActionIcon.ADD, tr("Moderation geben"), false) {
            if (guarded { rpc.setGroupMemberRole(groupId, target, ChatGroupRole.MODERATOR) } != null) reload()
        }
    }
    if (me == ChatGroupRole.OWNER && member.role == ChatGroupRole.MODERATOR) {
        act(ActionIcon.CANCEL, tr("Moderation entziehen"), false) {
            if (guarded { rpc.setGroupMemberRole(groupId, target, ChatGroupRole.MEMBER) } != null) reload()
        }
    }
    if (me == ChatGroupRole.OWNER) {
        act(ActionIcon.EDIT, tr("Leitung übergeben"), true) {
            if (guarded { rpc.transferGroupOwnership(groupId, target) } != null) reload()
        }
    }
    val mayRemove =
        (me == ChatGroupRole.OWNER && member.role != ChatGroupRole.OWNER) ||
            (me == ChatGroupRole.MODERATOR && member.role == ChatGroupRole.MEMBER)
    if (mayRemove) {
        act(ActionIcon.REMOVE, tr("Entfernen"), true) {
            if (guarded { rpc.removeGroupMember(groupId, target) } != null) reload()
        }
    }
}
