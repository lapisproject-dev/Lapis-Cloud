package network.lapis.cloud.client

import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import network.lapis.cloud.shared.domain.FiscalYearHistoryDto
import network.lapis.cloud.shared.rpc.IFiscalYearCloseService

/** `/ledger/fiscal-years/:year` (V1.9.404): the history of one year, newest first. The route guard allows TREASURER/ADMIN only. */
internal fun renderFiscalYearDetailScreen(
    container: SimplePanel,
    year: Int,
) {
    container.detailPage(
        listRoute = ledgerListRoute(LedgerTab.FISCAL_YEARS),
        load = { rpcService<IFiscalYearCloseService>().getFiscalYearHistory(year) },
    ) { body, history ->
        body.pageHeader(gettext("Verlauf des Geschäftsjahres %1", history.year))
        renderFiscalHistory(body, history)
    }
}

private fun renderFiscalHistory(
    body: SimplePanel,
    history: FiscalYearHistoryDto,
) {
    if (history.events.isEmpty()) {
        body.div(tr("Für dieses Jahr gibt es noch keine Einträge.")) { addCssClasses("text-muted") }
        return
    }
    if (history.truncated) {
        body.div(tr("Angezeigt werden nur die neuesten Einträge.")) { addCssClasses("text-muted small") }
    }
    history.events.forEach { event ->
        val entry = body.div(className = "border-bottom py-2 fiscal-history-entry")
        entry.div(fiscalYearEventText(event.event)) { addCssClasses("fw-semibold") }
        val actor = event.actorDisplayName ?: gettext("Unbekannte Person")
        val who = event.actorRole?.let { gettext("%1 (%2)", actor, fiscalYearRoleText(it)) } ?: actor
        entry.div(sanitizeUntrustedI18nText(gettext("%1 · %2", formatSystemDateTime(event.occurredAt), who))) {
            addCssClasses("text-muted small")
        }
        if (event.postedCount != null && event.draftCount != null) {
            entry.div(gettext("Gebuchte Buchungen: %1, Entwürfe: %2", event.postedCount, event.draftCount)) {
                addCssClasses("text-muted small")
            }
        }
        event.note?.let { entry.untrustedDiv(it) }
    }
}
