package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.H2
import io.kvision.html.div
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.ChatGroupInvitationDto
import network.lapis.cloud.shared.domain.ChatGroupSummaryDto

internal const val GROUP_LIST_HEADING_ID = "lapis-group-chat-list-heading"
private const val GROUP_LIST_LISTENER_KEY = "group-chat-list"

/**
 * V1.9.382 -- the "Gruppenchats" block of the Nachrichten page: the invitations (when there are any), the groups newest-activity first
 * ([sortInboxRows], the same order rule as the conversations) and "Gruppenchat anlegen". Rendered only while the group chats are on. A live signal
 * ([MessagingEvents]) reloads just this block; an open conversation of the list below is never touched. [onOpen] opens one group (with the member
 * panel for a freshly created one).
 */
internal fun SimplePanel.groupChatSection(
    rpc: GroupChatRpc,
    onOpen: (groupId: String, withMembers: Boolean) -> Unit,
) {
    val root = this
    val head = hPanel(spacing = 8) { addCssClass("align-items-center") }
    val title = H2(content = tr("Gruppenchats"), className = "h5 flex-grow-1 mb-0")
    title.setAttribute("id", GROUP_LIST_HEADING_ID)
    title.setAttribute("tabindex", "-1")
    head.add(title)
    val create = newActionButton(ActionIcon.ADD, tr("Gruppenchat anlegen"), ButtonStyle.OUTLINESECONDARY, small = true)
    head.add(create)
    val formHost = simplePanel()
    val content = simplePanel()

    lateinit var reload: () -> Unit
    reload = {
        AppScope.launch {
            val groups = guarded { rpc.listMyGroups() } ?: return@launch
            val invitations = guarded { rpc.listMyGroupInvitations() } ?: emptyList()
            content.removeAll()
            renderGroupSectionContent(content, groups, invitations, rpc, onOpen) { reload() }
        }
        Unit
    }
    create.onClick {
        formHost.removeAll()
        formHost.groupChatCreateForm(
            rpc = rpc,
            onCreated = { group ->
                formHost.removeAll()
                onOpen(group.id, true)
            },
            onCancel = { formHost.removeAll() },
        )
    }
    MessagingEvents.register(GROUP_LIST_LISTENER_KEY) {
        if (root.getElement()?.isConnected == true) reload() else MessagingEvents.unregister(GROUP_LIST_LISTENER_KEY)
    }
    reload()
}

private fun renderGroupSectionContent(
    host: SimplePanel,
    groups: List<ChatGroupSummaryDto>,
    invitations: List<ChatGroupInvitationDto>,
    rpc: GroupChatRpc,
    onOpen: (String, Boolean) -> Unit,
    reload: () -> Unit,
) {
    host.renderGroupInvitationsBlock(invitations, rpc, onChanged = reload, onAccepted = { onOpen(it, false) })
    if (groups.isEmpty() && invitations.isEmpty()) {
        host.div(tr("Sie sind noch in keinem Gruppenchat."), className = "text-muted")
        return
    }
    val list = host.vPanel(spacing = 6)
    sortInboxRows(groups.map(::GroupRow)).filterIsInstance<GroupRow>().forEach { row ->
        list.renderGroupRow(row.group) { onOpen(it, false) }
    }
}
