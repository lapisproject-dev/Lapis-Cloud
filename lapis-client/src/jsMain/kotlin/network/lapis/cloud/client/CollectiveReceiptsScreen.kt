package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.form.check.CheckBox
import io.kvision.form.check.checkBox
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import io.kvision.table.cell
import io.kvision.table.row
import kotlinx.browser.window
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CollectiveReceiptDecisionInput
import network.lapis.cloud.shared.domain.CollectiveReceiptLegacyDecision
import network.lapis.cloud.shared.domain.CollectiveReceiptOverviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPageQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptRowDto
import network.lapis.cloud.shared.domain.CollectiveReceiptRunDto
import network.lapis.cloud.shared.domain.CollectiveReceiptRunInput
import network.lapis.cloud.shared.domain.CollectiveReceiptRunState
import network.lapis.cloud.shared.domain.CollectiveReceiptSelection
import network.lapis.cloud.shared.domain.CollectiveReceiptState
import network.lapis.cloud.shared.domain.MAX_POSTAL_INVITATION_RECIPIENTS
import network.lapis.cloud.shared.domain.PostalDeliveryStatus
import network.lapis.cloud.shared.domain.collectiveReceiptPdfPath
import network.lapis.cloud.shared.rpc.IDonationReceiptService
import org.w3c.dom.HTMLElement

private const val POLL_INTERVAL_MS = 3000

/** Polls [tick] as long as [anchor] is part of the page; the ONE timer of this screen. */
private fun pollWhileAttached(
    anchor: SimplePanel,
    tick: suspend () -> Boolean,
) {
    window.setTimeout({
        val element = anchor.getElement() as? HTMLElement
        if (element != null && element.isConnected) {
            AppScope.launch {
                if (tick()) pollWhileAttached(anchor, tick)
            }
        }
    }, POLL_INTERVAL_MS)
}

fun renderCollectiveReceiptsScreen(container: SimplePanel) {
    val root = container.dataScreenRoot()
    root.pageHeader(tr("Sammelbestätigungen"), intro = PageIntros.forRoute(Routes.COLLECTIVE_RECEIPTS))
    lateinit var data: DataSection
    data =
        root.vPanel(spacing = 8).dataSection<CollectiveReceiptOverviewDto>(
            isEmpty = { false },
            load = { guarded { rpcService<IDonationReceiptService>().getCollectiveReceiptOverview() } },
            render = { host, overview -> renderOverview(host, overview) { data.reload() } },
        )
    data.reload()
}

private fun canStart(): Boolean = AppState.hasRole(AccountRole.TREASURER, AccountRole.ADMIN)

private fun renderOverview(
    host: SimplePanel,
    overview: CollectiveReceiptOverviewDto,
    reload: () -> Unit,
) {
    if (!overview.enabled) {
        val box = host.div(className = "alert alert-warning d-flex flex-wrap align-items-center gap-2")
        box.div(tr("Sammelbestätigungen sind ausgeschaltet. Eine Vorschau ist möglich, das Ausstellen und Versenden nicht."))
        if (AppState.hasRole(AccountRole.ADMIN)) {
            box.link(tr("Zur Einstellung"), url = "#${Routes.ORGANIZATION}?section=spendenbescheinigungen")
        }
    }
    val previewHost = SimplePanel()
    val runHost = SimplePanel()
    if (overview.years.isEmpty()) {
        host.p(tr("Für abgelaufene Jahre gibt es keine Spenden, die noch zu bescheinigen wären.")) { addCssClasses("text-muted") }
    } else {
        host.h2(tr("Vorschau")) { addCssClass("h5") }
        val form = host.lapisForm()
        val year =
            form.selectField(
                label = tr("Kalenderjahr"),
                options = overview.years.map { it.toString() to it.toString() },
                value = overview.years.first().toString(),
                required = true,
            )
        val button = newActionButton(ActionIcon.VIEW, tr("Vorschau anzeigen"), ButtonStyle.PRIMARY)
        form.buttons(primary = button)
        button.onClick {
            form.submit(button) {
                val query = CollectiveReceiptPreviewQuery(year = year.value.toInt())
                val preview = guarded { rpcService<IDonationReceiptService>().previewCollectiveReceipts(query) } ?: return@submit
                previewHost.removeAll()
                renderPreview(previewHost, preview, overview) { run ->
                    previewHost.removeAll()
                    renderRun(runHost, run.id, overview.enabled)
                }
            }
        }
        host.add(previewHost)
    }
    if (overview.runs.isNotEmpty()) {
        host.h2(tr("Läufe")) { addCssClass("h5") }
        val table =
            host.masterTable(
                tr("Läufe"),
                listOf(
                    TableHeader(tr("Kalenderjahr")),
                    TableHeader(tr("Stand")),
                    TableHeader(tr("Gestartet")),
                    TableHeader(title = tr("Spender"), numeric = true),
                    TableHeader(title = tr("Summe"), numeric = true),
                    TableHeader(""),
                ),
            )
        overview.runs.forEach { run ->
            table.row {
                textCell(run.year.toString())
                textCell(trusted(receiptRunStateLabel(run.state)))
                textCell(trusted(formatSystemDateTime(run.startedAt)))
                numCell(run.donorCount.toString())
                numCell { moneySpan(run.totalAmount) }
                cell {
                    val open = actionButton(ActionIcon.VIEW, tr("Anzeigen"), small = true)
                    open.onClick {
                        runHost.removeAll()
                        renderRun(runHost, run.id, overview.enabled)
                    }
                }
            }
        }
    }
    host.add(runHost)
}

private fun renderPreview(
    host: SimplePanel,
    preview: CollectiveReceiptPreviewDto,
    overview: CollectiveReceiptOverviewDto,
    onStarted: (CollectiveReceiptRunDto) -> Unit,
) {
    val summary = host.hPanel(spacing = 8) { addCssClasses("flex-wrap") }
    summary.div(gettext("%1 Spender, %2 Buchungen", preview.donorCount, preview.entryCount))
    summary.moneySpan(preview.totalAmount)
    preview.exclusions.forEach {
        host.div(gettext("%1: %2 Buchungen nicht enthalten", receiptExclusionLabel(it.reason), it.count)) {
            addCssClasses("text-muted small")
        }
    }
    val table =
        host.masterTable(
            tr("Vorschau"),
            listOf(
                TableHeader(tr("Spender")),
                TableHeader(title = tr("Buchungen"), numeric = true),
                TableHeader(title = tr("Summe"), numeric = true),
                TableHeader(tr("Hinweis")),
            ),
        )
    var cursor = preview.nextAfterDonorId

    fun addRows(donors: List<network.lapis.cloud.shared.domain.CollectiveReceiptDonorPreviewDto>) {
        donors.forEach { donor ->
            table.row {
                textCell(donor.donorDisplayName)
                numCell(donor.entryCount.toString())
                numCell { moneySpan(donor.totalAmount) }
                cell {
                    if (donor.noAddress) div(tr("Anschrift fehlt"))
                    if (donor.legacyWarning) div(tr("Möglicherweise schon einzeln bescheinigt"))
                }
            }
        }
    }
    addRows(preview.donors)
    val more = host.actionButton(ActionIcon.NEXT, tr("Mehr laden"))
    if (cursor == null) more.hide()
    more.onClick {
        runGuardedAction(more) {
            val query = CollectiveReceiptPreviewQuery(year = preview.year, afterDonorId = cursor)
            val next = guarded { rpcService<IDonationReceiptService>().previewCollectiveReceipts(query) } ?: return@runGuardedAction
            addRows(next.donors)
            cursor = next.nextAfterDonorId
            if (cursor == null) more.hide()
        }
    }
    if (!canStart()) return

    val decisions = mutableMapOf<String, CollectiveReceiptLegacyDecision>()
    val startReason = host.div(className = "text-muted small") { setAttribute("id", "collective-start-reason") }
    val startButton = newActionButton(ActionIcon.FINALIZE, tr("Lauf starten"), ButtonStyle.PRIMARY)

    fun blockedReason(): String? =
        when {
            !overview.enabled -> gettext("Sammelbestätigungen sind ausgeschaltet.")
            !overview.taxExemptionConfigured -> gettext("Die Angaben zur Steuerbefreiung fehlen.")
            preview.donorCount == 0 -> gettext("Es gibt nichts zu bescheinigen.")
            preview.legacyDonors.any { it.donorMemberId !in decisions } ->
                gettext("Bitte entscheiden Sie bei jedem markierten Spender.")
            else -> null
        }

    fun refreshStart() {
        val reason = blockedReason()
        startReason.content = reason ?: ""
        startButton.setAttribute("aria-disabled", (reason != null).toString())
    }
    if (preview.legacyDonors.isNotEmpty()) {
        host.p(
            tr(
                "Für diese Spender liegt bereits ein archivierter Einzelbeleg mit gleichem Namen und Datum vor. Bitte entscheiden " +
                    "Sie für jeden Spender.",
            ),
        )
        preview.legacyDonors.forEach { donor ->
            val box = host.vPanel(spacing = 2)
            box.untrustedDiv(donor.donorDisplayName, className = "fw-bold")
            box.segmentedRadioGroup<CollectiveReceiptLegacyDecision?>(
                options =
                    listOf(
                        SegmentOption(value = CollectiveReceiptLegacyDecision.INCLUDE, label = tr("Trotzdem bescheinigen")),
                        SegmentOption(value = CollectiveReceiptLegacyDecision.EXCLUDE, label = tr("Nicht aufnehmen")),
                    ),
                selected = null,
                ariaLabel = tr("Entscheidung zum Altbeleg"),
            ) { choice ->
                if (choice != null) decisions[donor.donorMemberId] = choice
                refreshStart()
            }
        }
    }
    host.add(startButton)
    startButton.setAttribute("aria-describedby", "collective-start-reason")
    refreshStart()
    val requestId = window.asDynamic().crypto.randomUUID() as String
    startButton.onClick {
        if (blockedReason() != null) return@onClick
        runGuardedAction(startButton) {
            val input =
                CollectiveReceiptRunInput(
                    year = preview.year,
                    fingerprint = preview.fingerprint,
                    decisions = decisions.map { CollectiveReceiptDecisionInput(donorMemberId = it.key, decision = it.value) },
                    requestId = requestId,
                )
            val run = guarded { rpcService<IDonationReceiptService>().startCollectiveReceiptRun(input) } ?: return@runGuardedAction
            onStarted(run)
        }
    }
}

private fun renderRun(
    host: SimplePanel,
    runId: String,
    enabled: Boolean,
) {
    val box = host.vPanel(spacing = 6)
    val progress = box.div { setAttribute("role", "status") }
    val rowsHost = box.vPanel(spacing = 6)

    fun show(run: CollectiveReceiptRunDto) {
        progress.content =
            gettext(
                "Lauf %1: %2 ausgestellt, %3 ausstehend, %4 übersprungen",
                run.year,
                run.issuedCount,
                run.plannedCount,
                run.skippedCount,
            )
    }

    fun loadRows() {
        rowsHost.removeAll()
        renderReceiptRows(rowsHost, runId, enabled)
    }
    AppScope.launch {
        val run = guarded { rpcService<IDonationReceiptService>().getCollectiveReceiptRun(runId) } ?: return@launch
        show(run)
        if (run.state == CollectiveReceiptRunState.RUNNING) {
            pollWhileAttached(box) {
                val next = guarded { rpcService<IDonationReceiptService>().getCollectiveReceiptRun(runId) }
                if (next == null) {
                    false
                } else {
                    show(next)
                    val running = next.state == CollectiveReceiptRunState.RUNNING
                    if (!running) loadRows()
                    running
                }
            }
        } else {
            loadRows()
        }
    }
}

private fun renderReceiptRows(
    host: SimplePanel,
    runId: String,
    enabled: Boolean,
) {
    val selected = linkedMapOf<String, CheckBox>()
    val selectable = canStart() && enabled
    val table =
        host.masterTable(
            tr("Sammelbestätigungen dieses Laufs"),
            listOf(
                TableHeader(tr("Auswahl")),
                TableHeader(tr("Spender")),
                TableHeader(title = tr("Summe"), numeric = true),
                TableHeader(tr("Stand")),
                TableHeader(tr("Versand")),
                TableHeader(""),
            ),
        )
    val count = host.div(className = "text-muted small") { setAttribute("role", "status") }
    var cursor: String? = null

    fun chosen(): List<String> = selected.filterValues { it.value }.keys.toList()

    fun updateCount() {
        val n = chosen().size
        count.content = ngettext("%1 Bestätigung ausgewählt", "%1 Bestätigungen ausgewählt", n, n)
    }

    fun addRow(row: CollectiveReceiptRowDto) {
        table.row {
            cell {
                if (selectable && row.state == CollectiveReceiptState.ISSUED) {
                    val box = checkBox(false) { addCssClass("m-0") }
                    box.input.setAttribute("aria-label", resolvedAttributeText(gettext("Auswählen")))
                    box.subscribe { updateCount() }
                    selected[row.id] = box
                }
            }
            textCell(row.donorDisplayName)
            numCell { moneySpan(row.totalAmount) }
            cell {
                statusBadge(receiptStateLabel(row.state), receiptStateColor(row.state))
                row.skipReason?.let { div(receiptSkipReasonLabel(it), className = "small text-muted") }
            }
            cell {
                row.mailQueuedAt?.let { div(gettext("E-Mail am %1", formatDate(toOrganizationZone(it).date))) }
                when (row.postalStatus) {
                    PostalDeliveryStatus.SENT -> div(tr("Brief versendet"))
                    PostalDeliveryStatus.FAILED -> div(tr("Brief fehlgeschlagen"))
                    else -> Unit
                }
                if (row.state == CollectiveReceiptState.ISSUED && !row.hasEmail) div(tr("Ohne E-Mail-Adresse"))
            }
            cell {
                if (row.state == CollectiveReceiptState.ISSUED) {
                    link(tr("PDF"), url = collectiveReceiptPdfPath(row.id), target = "_blank")
                }
            }
        }
    }
    val more = host.actionButton(ActionIcon.NEXT, tr("Mehr laden"))
    more.hide()

    fun load() {
        runGuardedAction(more) {
            val query = CollectiveReceiptPageQuery(afterId = cursor)
            val page = guarded { rpcService<IDonationReceiptService>().listCollectiveReceipts(runId, query) } ?: return@runGuardedAction
            page.rows.forEach(::addRow)
            cursor = page.nextAfterId
            if (cursor == null) more.hide() else more.show()
            updateCount()
        }
    }
    more.onClick { load() }
    load()
    if (!selectable) return

    val actions = host.buttonRow()
    val mailButton = actions.actionButton(ActionIcon.SEND, tr("Per E-Mail benachrichtigen"))
    mailButton.onClick {
        val ids = chosen()
        if (ids.isEmpty()) return@onClick
        confirmDialog(
            title = tr("E-Mails versenden?"),
            message = gettext("Die ausgewählten Spender erhalten eine E-Mail mit einem Link auf „Meine Daten“."),
            confirmLabel = tr("Versenden"),
            confirmStyle = ButtonStyle.PRIMARY,
        ) {
            runGuardedAction(mailButton) {
                val input = CollectiveReceiptSelection(runId = runId, receiptIds = ids)
                val result = guarded { rpcService<IDonationReceiptService>().sendCollectiveReceiptMails(input) } ?: return@runGuardedAction
                notifySuccess(gettext("%1 E-Mails vorgemerkt, %2 nicht versendet.", result.queued, result.skipped))
                host.removeAll()
                renderReceiptRows(host, runId, enabled)
            }
        }
    }
    val postHost = host.vPanel(spacing = 2)
    actions.renderPostalMailGate { gate ->
        val postButton = gate.actionButton(ActionIcon.SEND, tr("Per Post versenden"), ButtonStyle.OUTLINEDANGER)
        postButton.onClick {
            val ids = chosen()
            if (ids.isEmpty()) return@onClick
            if (ids.size > MAX_POSTAL_INVITATION_RECIPIENTS) {
                notifyError(gettext("Höchstens %1 Briefe je Versand.", MAX_POSTAL_INVITATION_RECIPIENTS))
                return@onClick
            }
            confirmDialog(
                title = tr("Briefe versenden?"),
                message = gettext("%1 Briefe werden über Letterxpress verschickt. Das verursacht Kosten und ist endgültig.", ids.size),
                confirmLabel = tr("Versenden"),
            ) {
                runGuardedAction(postButton) {
                    val input = CollectiveReceiptSelection(runId = runId, receiptIds = ids)
                    val logs =
                        guarded { rpcService<IDonationReceiptService>().dispatchCollectiveReceiptsByPost(input) }
                            ?: return@runGuardedAction
                    postHost.removeAll()
                    logs.forEach { postHost.renderPostalDispatchOutcome(it) }
                }
            }
        }
    }
}
