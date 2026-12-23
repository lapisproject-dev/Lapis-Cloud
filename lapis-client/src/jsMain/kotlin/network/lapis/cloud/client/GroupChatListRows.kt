package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.TAG
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupSummaryDto
import network.lapis.cloud.shared.rpc.GroupChatMembershipLimitException

/** A group chat in the one list of the Nachrichten page (after the conversations when two rows share a time). */
internal class GroupRow(
    val group: ChatGroupSummaryDto,
) : InboxRow {
    override val sortAt: LocalDateTime get() = group.lastActivityAt
    override val typeRank: Int get() = 1
    override val id: String get() = group.id
}

/**
 * One row: a plain button (it opens a SEPARATE view, so no `aria-expanded`), the type marker as icon AND word, the member count, the time and the
 * unread badge. The group name is foreign text: it goes through [sanitizeUntrustedI18nText] only.
 */
internal fun SimplePanel.renderGroupRow(
    group: ChatGroupSummaryDto,
    onOpen: (String) -> Unit,
): Button {
    val unread = group.unreadCount > 0
    val card = vPanel(spacing = 4) { addCssClasses(if (unread) "border border-primary rounded p-2" else "border rounded p-2") }
    val head = card.hPanel(spacing = 8) { addCssClass("align-items-center") }
    val open = Button(sanitizeUntrustedI18nText(group.name), style = ButtonStyle.LINK)
    open.addCssClasses("flex-grow-1 text-start p-0")
    if (unread) open.addCssClass("fw-bold")
    open.setAttribute("type", "button")
    open.onClick { onOpen(group.id) }
    head.add(open)
    val marker = head.hPanel(spacing = 4) { addCssClasses("align-items-center text-muted small flex-shrink-0") }
    marker.tag(TAG.I, className = ActionIcon.CHAT.css) { setAttribute("aria-hidden", "true") }
    marker.span(tr("Gruppenchat"))
    head.div(groupMemberCountText(group.memberCount)) { addCssClasses("text-muted small") }
    head.div(formatSystemDateTime(group.lastActivityAt)) { addCssClasses("text-muted small") }
    if (unread) head.statusBadge(unreadGroupBadge(group.unreadCount), "primary")
    return open
}

/**
 * "Einladungen (n)" above the list: who invited the member to which group, "Ablehnen" on the left and "Annehmen" on the right (order of the
 * confirmations, R27). A membership limit keeps the invitation and says so in one sentence. Accepting opens the group ([onAccepted]).
 */
internal fun SimplePanel.renderGroupInvitationsBlock(
    invitations: List<ChatGroupInvitationDto>,
    rpc: GroupChatRpc,
    onChanged: () -> Unit,
    onAccepted: (String) -> Unit,
) {
    if (invitations.isEmpty()) return
    val block = vPanel(spacing = 6)
    block.div(gettext("Einladungen (%1)", invitations.size)) { addCssClasses("fw-bold") }
    val limit = block.div(className = "text-muted small") { setAttribute("role", "status") }
    invitations.forEach { invitation ->
        val card = block.vPanel(spacing = 4) { addCssClasses("border rounded p-2") }
        card.untrustedDiv(invitation.groupName, className = "fw-bold")
        card.div(
            gettext("Eingeladen von %1", sanitizeUntrustedI18nText(invitation.inviterDisplayName)),
        ) { addCssClasses("text-muted small") }
        val buttons = card.hPanel(spacing = 8)
        val decline = newActionButton(ActionIcon.CANCEL, tr("Ablehnen"), ButtonStyle.OUTLINESECONDARY, small = true)
        val accept = newActionButton(ActionIcon.ADD, tr("Annehmen"), ButtonStyle.OUTLINEPRIMARY, small = true)
        buttons.add(decline)
        buttons.add(accept)
        decline.onClick {
            AppScope.launch {
                if (guarded { rpc.declineGroupInvitation(invitation.id) } != null) onChanged()
            }
        }
        accept.onClick {
            AppScope.launch {
                val group =
                    guardedCatching<GroupChatMembershipLimitException, ChatGroupSummaryDto>(
                        onRefused = { limit.content = tr("Sie sind bereits in so vielen Gruppenchats, wie möglich sind.") },
                    ) { rpc.acceptGroupInvitation(invitation.id) }
                if (group != null) onAccepted(group.id)
            }
        }
    }
}
