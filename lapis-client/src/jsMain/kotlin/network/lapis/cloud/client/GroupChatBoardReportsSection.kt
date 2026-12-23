package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.ChatGroupEscalatedReportDto

/** Only the BOARD (by its BASE role) sees and works the group chat reports that were escalated; the server decides again on every call. */
internal fun groupChatBoardReportsVisible(): Boolean =
    AppState.session?.groupChatEnabled == true && AppState.session?.baseRole == AccountRole.BOARD

/**
 * V1.9.382 -- "Gruppenchat-Meldungen an den Vorstand": reports against a member of a group's leadership. Each row shows reason, time, sender and
 * text (foreign text, sanitized) and "Meldung schließen". It names neither the reporter nor the group. Closing a report does not hide the message
 * (a known limit, documented in `group-chat.adoc`).
 */
internal fun SimplePanel.groupChatBoardReportsSection(rpc: GroupChatRpc) {
    val host = vPanel(spacing = 6)
    lateinit var load: () -> Unit
    load = {
        AppScope.launch {
            val reports = guarded { rpc.listEscalatedGroupReports() } ?: return@launch
            host.removeAll()
            if (reports.isEmpty()) host.div(tr("Keine offenen Meldungen."), className = "text-muted")
            reports.forEach { renderEscalated(host, it, rpc) { load() } }
        }
        Unit
    }
    load()
}

private fun renderEscalated(
    host: SimplePanel,
    report: ChatGroupEscalatedReportDto,
    rpc: GroupChatRpc,
    reload: () -> Unit,
) {
    val card = host.vPanel(spacing = 2) { addCssClasses("border rounded p-2") }
    val line = card.hPanel(spacing = 8) { addCssClass("align-items-center") }
    line.span(reportReasonLabel(report.reason), className = "fw-bold small")
    line.span(formatSystemDateTime(report.createdAt), className = "text-muted small")
    card.untrustedDiv(report.senderDisplayName, className = "small")
    val text = report.body
    if (text !=
        null
    ) {
        card.untrustedDiv(text, className = "text-break")
    } else {
        card.div(visibilityText(report.visibility), className = "text-muted")
    }
    val close = newActionButton(ActionIcon.CLOSE, tr("Meldung schließen"), ButtonStyle.OUTLINESECONDARY, small = true)
    close.onClick {
        AppScope.launch {
            if (guarded { rpc.resolveEscalatedGroupReport(report.id) } != null) reload()
        }
    }
    card.add(close)
}
