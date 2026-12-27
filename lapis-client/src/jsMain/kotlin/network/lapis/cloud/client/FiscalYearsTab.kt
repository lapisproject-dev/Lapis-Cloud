package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.link
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import network.lapis.cloud.shared.domain.FiscalYearOverviewDto
import network.lapis.cloud.shared.domain.FiscalYearRowDto
import network.lapis.cloud.shared.domain.FiscalYearState
import network.lapis.cloud.shared.rpc.IFiscalYearCloseService

/** The route (no `#`) of the history page of [year]. */
internal fun fiscalYearRoute(year: Int): String = Routes.LEDGER_FISCAL_YEAR_DETAIL.replace(":year", year.toString())

/** V1.9.404: the tab "Geschäftsjahre" (TREASURER/ADMIN). Which action is offered is decided by the server's `can*` flags alone. */
internal fun renderFiscalYearsTab(root: SimplePanel) {
    root.div(tr("Schatzmeisterei und Administration schließen hier ein Geschäftsjahr im Vier-Augen-Prinzip ab.")) {
        addCssClasses("text-muted small")
    }
    var section: DataSection? = null
    section =
        root.dataSection<FiscalYearOverviewDto>(
            emptyText = gettext("Es gibt noch kein abgelaufenes Geschäftsjahr mit Buchungen."),
            isEmpty = { it.years.isEmpty() },
            load = { guarded { rpcService<IFiscalYearCloseService>().getFiscalYearOverview() } },
            render = { body, overview -> renderOverview(body, overview) { section?.reload() } },
        )
    section.reload()
}

private fun renderOverview(
    body: SimplePanel,
    overview: FiscalYearOverviewDto,
    reload: () -> Unit,
) {
    overview.lockedThrough?.let {
        body.div(gettext("Abgeschlossen bis einschließlich %1.", formatDate(it))) { addCssClasses("fw-semibold") }
    }
    val next =
        overview.years.firstOrNull { it.state == FiscalYearState.CLOSE_REQUESTED }
            ?: overview.years.firstOrNull { it.canRequest }
    if (next != null) {
        val card = body.div(className = "card card-body mb-2 fiscal-next-step")
        card.h2(tr("Nächster Schritt")) { addCssClass("h6") }
        card.div(nextStepText(next))
        renderFiscalActions(card, next, reload)
    }
    body.dataTable(columns = fiscalColumns(reload), rows = overview.years.sortedByDescending { it.year })
}

private fun nextStepText(row: FiscalYearRowDto): String =
    when {
        row.state != FiscalYearState.CLOSE_REQUESTED -> gettext("Der Abschluss für %1 kann beantragt werden.", row.year)
        row.canConfirm || row.canReject -> gettext("Der Antrag für %1 wartet auf Ihre Entscheidung.", row.year)
        else -> gettext("Der Antrag für %1 wartet auf die Entscheidung einer zweiten Person.", row.year)
    }

private fun fiscalColumns(reload: () -> Unit): List<DataColumn<FiscalYearRowDto>> =
    listOf(
        textColumn(title = tr("Geschäftsjahr"), primary = true) { row: FiscalYearRowDto -> row.year.toString() },
        DataColumn(
            title = tr("Status"),
            cell = { container, row -> container.statusBadge(fiscalYearStateText(row.state), fiscalYearStateColor(row.state)) },
        ),
        textColumn(title = tr("Gebucht"), numeric = true) { row: FiscalYearRowDto -> row.postedCount.toString() },
        textColumn(title = tr("Entwürfe"), numeric = true) { row: FiscalYearRowDto -> row.draftCount.toString() },
        DataColumn(
            title = tr("Angaben"),
            cell = { container, row -> fiscalRowInfo(container, row) },
        ),
        DataColumn(
            title = tr("Aktionen"),
            cell = { container, row -> renderFiscalActions(container, row, reload) },
        ),
    )

private fun fiscalRowInfo(
    container: Container,
    row: FiscalYearRowDto,
) {
    val unknown = gettext("Unbekannte Person")

    fun line(text: String) {
        container.div(sanitizeUntrustedI18nText(text)) { addCssClasses("text-muted small") }
    }
    when (row.state) {
        FiscalYearState.CLOSE_REQUESTED -> {
            row.requestedAt?.let {
                line(gettext("Beantragt am %1 von %2", formatSystemDateTime(it), row.requestedByDisplayName ?: unknown))
            }
            row.requestNote?.let { line(it) }
        }
        FiscalYearState.CLOSED ->
            row.confirmedAt?.let {
                line(gettext("Bestätigt am %1 von %2", formatSystemDateTime(it), row.confirmedByDisplayName ?: unknown))
            }
        FiscalYearState.REOPENED -> {
            row.reopenedAt?.let {
                line(gettext("Wiedereröffnet am %1 von %2", formatSystemDateTime(it), row.reopenedByDisplayName ?: unknown))
            }
            row.reopenReason?.let { line(it) }
        }
        FiscalYearState.OPEN -> Unit
    }
}

private fun renderFiscalActions(
    host: Container,
    row: FiscalYearRowDto,
    reload: () -> Unit,
) {
    val actions = host.hPanel(spacing = 6) { addCssClasses("flex-wrap align-items-center") }

    fun action(
        label: String,
        style: ButtonStyle,
        run: () -> Unit,
    ) {
        actions.button(label, style = style) { addCssClass("btn-sm") }.onClick { run() }
    }
    if (row.canRequest) action(tr("Abschluss beantragen"), ButtonStyle.PRIMARY) { openRequestCloseDialog(row, reload) }
    if (row.canConfirm) action(tr("Abschluss bestätigen"), ButtonStyle.OUTLINEDANGER) { openConfirmCloseDialog(row, reload) }
    if (row.canReject) action(tr("Antrag ablehnen"), ButtonStyle.OUTLINESECONDARY) { openRejectCloseDialog(row, reload) }
    if (row.canWithdraw) action(tr("Antrag zurückziehen"), ButtonStyle.OUTLINESECONDARY) { openWithdrawCloseDialog(row, reload) }
    if (row.canReopen) action(tr("Wiedereröffnen"), ButtonStyle.OUTLINEDANGER) { openReopenDialog(row, reload) }
    actions.link(tr("Verlauf"), url = "#${fiscalYearRoute(row.year)}", dataNavigo = false)
}
