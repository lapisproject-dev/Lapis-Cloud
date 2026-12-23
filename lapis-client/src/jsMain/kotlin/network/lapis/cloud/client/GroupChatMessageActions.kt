package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.core.onEvent
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.simplePanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.ChatGroupMessageDto
import network.lapis.cloud.shared.domain.ChatGroupMessageKind
import network.lapis.cloud.shared.domain.ChatGroupMessageVisibility
import network.lapis.cloud.shared.domain.ChatGroupReportReason
import network.lapis.cloud.shared.domain.ChatGroupRole
import network.lapis.cloud.shared.rpc.GroupChatUnavailableException
import org.w3c.dom.HTMLElement

/** Marks the question of an open inline confirmation (a live reload leaves such a panel alone). */
internal const val INLINE_CONFIRM_CLASS = "lapis-inline-confirm"

/**
 * An inline confirmation in the order of the confirmations (R27): the sentence, "Abbrechen" on the left, the action on the right. [Esc] cancels. The
 * caller gets the focus back through [onCancel].
 */
internal fun SimplePanel.inlineConfirm(
    question: String,
    confirmLabel: String,
    icon: ActionIcon,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    div(question, className = "text-muted small mb-1 $INLINE_CONFIRM_CLASS").setAttribute("role", "status")
    val cancel = newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.OUTLINESECONDARY, small = true)
    val confirm = newActionButton(icon, confirmLabel, ButtonStyle.OUTLINEPRIMARY, small = true)
    cancel.onClick { onCancel() }
    confirm.onClick { onConfirm() }
    val row = hPanel(spacing = 8)
    row.add(cancel)
    row.add(confirm)
    onEvent {
        keydown = { event ->
            if (event.key == "Escape") {
                event.stopPropagation()
                onCancel()
            }
        }
    }
}

/**
 * The "..." of one message and the row of actions it opens. Own message: "Zurückziehen". Foreign message: "Melden", "Person blockieren" and, for the
 * leadership, "Ausblenden". A retraction that the server refuses shows the ONE fixed sentence [groupFrozenText] -- the same for a message that is
 * frozen and for one that is unknown; this view never says why (and never mentions a report).
 */
internal fun SimplePanel.groupMessageActions(
    groupId: String,
    message: ChatGroupMessageDto,
    myRole: ChatGroupRole,
    rpc: GroupChatRpc,
    onChanged: () -> Unit,
    notice: String = "",
    onNotice: (String) -> Unit = {},
    onClosed: () -> Unit = {},
) {
    if (message.kind != ChatGroupMessageKind.TEXT || message.visibility != ChatGroupMessageVisibility.VISIBLE) return
    val host = simplePanel()
    val toggle = newActionButton(ActionIcon.MORE, tr("Aktionen für diese Nachricht"), ButtonStyle.LIGHT, iconOnly = true)
    toggle.setAttribute("aria-expanded", "false")
    toggle.addCssClass("lapis-group-chat-more")
    val panel = host.simplePanel()
    host.add(toggle)
    val status = host.div(notice, className = "text-muted small") { setAttribute("role", "status") }

    fun say(text: String) {
        status.content = text
        onNotice(text)
    }

    fun collapse() {
        panel.removeAll()
        toggle.setAttribute("aria-expanded", "false")
        (toggle.getElement() as? HTMLElement)?.focus()
        onClosed()
    }

    fun showRow() {
        panel.removeAll()
        val row = panel.hPanel(spacing = 6) { addCssClass("flex-wrap") }

        fun action(
            icon: ActionIcon,
            label: String,
            run: () -> Unit,
        ) {
            val button = newActionButton(icon, label, ButtonStyle.OUTLINESECONDARY, small = true)
            button.onClick { run() }
            row.add(button)
        }

        fun confirmIn(
            question: String,
            label: String,
            icon: ActionIcon,
            run: suspend () -> Unit,
        ) {
            panel.removeAll()
            panel.inlineConfirm(
                question = question,
                confirmLabel = label,
                icon = icon,
                onCancel = { collapse() },
                onConfirm = { AppScope.launch { run() } },
            )
        }
        if (message.mine) {
            action(ActionIcon.CANCEL, tr("Zurückziehen")) {
                confirmIn(tr("Möchten Sie diese Nachricht zurückziehen?"), tr("Zurückziehen"), ActionIcon.CANCEL) {
                    try {
                        rpc.retractOwnGroupMessage(groupId, message.id)
                        onChanged()
                    } catch (e: GroupChatUnavailableException) {
                        say(groupFrozenText())
                        collapse()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        guarded { throw e }
                    }
                }
            }
        } else {
            action(ActionIcon.WARN, tr("Melden")) { showReportForm(groupId, message, rpc, panel, ::say, ::collapse) }
            action(ActionIcon.REMOVE, tr("Person blockieren")) {
                confirmIn(
                    tr("Nachrichten dieser Person werden Ihnen nicht mehr angezeigt, und sie kann Ihnen nicht mehr schreiben."),
                    tr("Blockieren"),
                    ActionIcon.REMOVE,
                ) {
                    val sender = message.senderId
                    if (sender != null && guarded { rpc.blockSender(sender) } != null) {
                        notifySuccess(tr("Die Person wurde blockiert."))
                        onChanged()
                    }
                }
            }
            if (myRole != ChatGroupRole.MEMBER) {
                action(ActionIcon.HIDE_HINT, tr("Ausblenden")) {
                    confirmIn(tr("Möchten Sie diese Nachricht für alle ausblenden?"), tr("Ausblenden"), ActionIcon.HIDE_HINT) {
                        if (guarded { rpc.hideGroupMessage(groupId, message.id) } != null) onChanged()
                    }
                }
            }
        }
    }
    toggle.onClick {
        if (toggle.getAttribute("aria-expanded") == "true") {
            collapse()
        } else {
            toggle.setAttribute("aria-expanded", "true")
            say("")
            showRow()
        }
    }
    host.onEvent { keydown = { event -> if (event.key == "Escape" && toggle.getAttribute("aria-expanded") == "true") collapse() } }
}

private fun showReportForm(
    groupId: String,
    message: ChatGroupMessageDto,
    rpc: GroupChatRpc,
    panel: SimplePanel,
    say: (String) -> Unit,
    collapse: () -> Unit,
) {
    panel.removeAll()
    val legendId = "lapis-group-report-legend-${message.id}"
    val set = panel.div(className = "border rounded p-2") { setAttribute("role", "radiogroup") }
    set.setAttribute("aria-labelledby", legendId)
    set.div(tr("Grund der Meldung"), className = "fw-bold small mb-1").setAttribute("id", legendId)
    var chosen: ChatGroupReportReason? = null
    val send = newActionButton(ActionIcon.SEND, tr("Meldung senden"), ButtonStyle.OUTLINEPRIMARY, small = true)
    send.disabled = true
    val radios = mutableMapOf<ChatGroupReportReason, Button>()
    ChatGroupReportReason.entries.forEach { reason ->
        val radio = Button(reportReasonLabel(reason), style = ButtonStyle.OUTLINESECONDARY)
        radio.addCssClasses("me-1 mb-1 lapis-dm-hit")
        radio.setAttribute("role", "radio")
        radio.setAttribute("type", "button")
        radio.setAttribute("aria-checked", "false")
        radio.onClick {
            chosen = reason
            radios.forEach { (r, b) -> b.setAttribute("aria-checked", (r == reason).toString()) }
            send.disabled = false
        }
        radios[reason] = radio
        set.add(radio)
    }
    val cancel = newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.OUTLINESECONDARY, small = true)
    cancel.onClick { collapse() }
    val buttons = set.hPanel(spacing = 8)
    buttons.add(cancel)
    buttons.add(send)
    send.onClick {
        val reason = chosen ?: return@onClick
        AppScope.launch {
            if (guarded { rpc.reportGroupMessage(groupId, message.id, reason) } != null) {
                // Never names a recipient: who sees the report is not told.
                say(tr("Die Nachricht wurde gemeldet."))
                collapse()
            }
        }
    }
    set.onEvent { keydown = { event -> if (event.key == "Escape") collapse() } }
}

/** A SYSTEM line: centred, muted, no actions. */
internal fun SimplePanel.groupSystemLine(message: ChatGroupMessageDto) {
    div(systemEventText(message.systemEvent, message.subjectDisplayName), className = "text-center text-muted small my-1")
}

/** The text of a message bubble: sender and time, then the body (foreign text, sanitized) or the sentence of its state. */
internal fun SimplePanel.groupMessageBubble(message: ChatGroupMessageDto) {
    val head = hPanel(spacing = 8) { addCssClasses("align-items-baseline") }
    head.untrustedSpan(message.senderDisplayName.orEmpty(), className = "fw-bold small")
    head.span(formatSystemDateTime(message.sentAt), className = "text-muted small")
    val body = message.body
    if (message.visibility == ChatGroupMessageVisibility.VISIBLE && body != null) {
        untrustedDiv(body, className = "text-break").setStyle("white-space", "pre-wrap")
    } else {
        div(visibilityText(message.visibility), className = "text-muted fst-italic")
    }
}

internal fun groupNewMessagesText(count: Int): String = gettext("%1 neue Nachrichten", count)
