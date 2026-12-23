package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import network.lapis.cloud.shared.domain.ChatGroupSummaryDto
import network.lapis.cloud.shared.domain.GroupChatRules
import network.lapis.cloud.shared.rpc.GroupChatOwnedLimitException

/**
 * "Gruppenchat anlegen": ONE field (the name; the server limits it to [GroupChatRules.NAME_MAX] characters) and a button. The name is sent as typed; the server
 * trims it. After creating, [onCreated] gets the new group (the screen opens it with the member panel, so the first invitation is one step away).
 * The owned-group limit is answered inline with one sentence.
 */
internal fun SimplePanel.groupChatCreateForm(
    rpc: GroupChatRpc,
    onCreated: (ChatGroupSummaryDto) -> Unit,
    onCancel: () -> Unit,
) {
    val form = lapisForm()
    val name = form.textField(label = tr("Name des Gruppenchats"), required = true)
    val refusal = div(className = "text-muted small") { setAttribute("role", "status") }
    val cancel = newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.OUTLINESECONDARY)
    val create = newActionButton(ActionIcon.ADD, tr("Anlegen"), ButtonStyle.OUTLINEPRIMARY)
    cancel.onClick { onCancel() }
    form.buttons(primary = create, cancel = cancel)
    create.onClick {
        form.submit(create) {
            refusal.content = ""
            val created =
                guardedCatching<GroupChatOwnedLimitException, ChatGroupSummaryDto>(
                    onRefused = { refusal.content = tr("Sie leiten bereits so viele Gruppenchats, wie möglich sind.") },
                ) { rpc.createGroup(name.value.trim()) }
            if (created != null) onCreated(created)
        }
    }
}
