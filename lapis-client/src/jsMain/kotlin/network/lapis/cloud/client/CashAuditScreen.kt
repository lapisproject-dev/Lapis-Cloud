package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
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
import io.kvision.table.HeaderCell
import io.kvision.table.Scope
import io.kvision.table.cell
import io.kvision.table.row
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.CashAuditBankLineDto
import network.lapis.cloud.shared.domain.CashAuditChainOutcome
import network.lapis.cloud.shared.domain.CashAuditGrantStatus
import network.lapis.cloud.shared.domain.CashAuditJournalEntryDto
import network.lapis.cloud.shared.domain.CashAuditJournalQuery
import network.lapis.cloud.shared.domain.CashAuditLogQuery
import network.lapis.cloud.shared.domain.CashAuditOpenItemDto
import network.lapis.cloud.shared.domain.CashAuditPageQuery
import network.lapis.cloud.shared.domain.CashAuditRules
import network.lapis.cloud.shared.domain.CashAuditSignOffInput
import network.lapis.cloud.shared.domain.CashAuditVerdict
import network.lapis.cloud.shared.domain.MyCashAuditGrantDto
import network.lapis.cloud.shared.domain.PostingSide
import network.lapis.cloud.shared.rpc.ICashAuditService

/*
 * V1.9.400 -- the workspace of a cash auditor. Read only except the audit note. This file uses ONLY ICashAuditService
 * (pinned by CashAuditClientScanTest): the auditor has no other finance right, so no other call may ever be tried here.
 */

/** The last chosen grant of this page load (kept so the return from a journal entry shows the same year). */
private var selectedGrantId: String? = null

/** The base route (no `#`) of the journal entries of a grant; the entry detail is `<base>/<id>`. */
private fun cashAuditJournalBase(grantId: String): String = "${Routes.CASH_AUDIT}/$grantId/journal"

private enum class CashAuditTab { JOURNAL, ACCOUNTS, COST_CENTERS, BANK, OPEN_ITEMS, LOG, SIGN_OFF }

fun renderCashAuditScreen(container: SimplePanel) {
    val root = container.dataScreenRoot()
    root.pageHeader(tr("Kassenprüfung"), intro = PageIntros.forRoute(Routes.CASH_AUDIT))
    lateinit var data: DataSection
    data =
        root.vPanel(spacing = 8).dataSection<List<MyCashAuditGrantDto>>(
            emptyText = gettext("Sie haben keinen Zugang zur Kassenprüfung."),
            isEmpty = { it.isEmpty() },
            load = { guarded { rpcService<ICashAuditService>().listMyCashAuditGrants() } },
            render = { host, grants -> renderGrantChooser(host, grants) },
        )
    data.reload()
}

private fun renderGrantChooser(
    host: SimplePanel,
    grants: List<MyCashAuditGrantDto>,
) {
    val body = SimplePanel()

    fun show(grant: MyCashAuditGrantDto) {
        selectedGrantId = grant.id
        body.removeAll()
        renderGrantWorkspace(body, grant)
    }
    val initial =
        grants.firstOrNull { it.id == selectedGrantId }
            ?: grants.firstOrNull { it.status == CashAuditGrantStatus.ACTIVE }
            ?: grants.first()
    if (grants.size > 1) {
        host.segmentedControl(
            options = grants.map { it.id to gettext("%1 (%2)", it.fiscalYear, cashAuditStatusLabel(it.status)) },
            selected = initial.id,
            ariaLabel = tr("Geschäftsjahr wählen"),
        ) { id -> grants.firstOrNull { it.id == id }?.let(::show) }
    }
    host.add(body)
    show(initial)
}

private fun renderGrantWorkspace(
    panel: SimplePanel,
    grant: MyCashAuditGrantDto,
) {
    panel.h2(gettext("Geschäftsjahr %1", grant.fiscalYear)) { addCssClass("h5") }
    if (grant.status != CashAuditGrantStatus.ACTIVE) {
        val text =
            when (grant.status) {
                CashAuditGrantStatus.REVOKED -> tr("Dieser Zugang wurde widerrufen.")
                CashAuditGrantStatus.NOT_YET_VALID -> tr("Dieser Zugang ist noch nicht wirksam.")
                else -> tr("Dieser Zugang ist abgelaufen.")
            }
        panel.div(text) { addCssClasses("alert alert-warning") }
        renderSignOffResult(panel, grant)
        return
    }
    panel.p(gettext("Zugang bis %1. Sie sehen die Finanzen nur lesend.", formatDate(grant.validUntil))) {
        addCssClasses("text-muted small")
    }
    val rendered = mutableSetOf<CashAuditTab>()
    var handle: PageTabsHandle<CashAuditTab>? = null
    handle =
        panel.pageTabs(
            tabs =
                listOf(
                    PageTab(CashAuditTab.JOURNAL, tr("Journal"), "audit-tab-journal", "audit-panel-journal"),
                    PageTab(CashAuditTab.ACCOUNTS, tr("Konten"), "audit-tab-accounts", "audit-panel-accounts"),
                    PageTab(CashAuditTab.COST_CENTERS, tr("Kostenstellen"), "audit-tab-costcenters", "audit-panel-costcenters"),
                    PageTab(CashAuditTab.BANK, tr("Kontoauszüge"), "audit-tab-bank", "audit-panel-bank"),
                    PageTab(CashAuditTab.OPEN_ITEMS, tr("Offene Posten"), "audit-tab-open", "audit-panel-open"),
                    PageTab(CashAuditTab.LOG, tr("Prüfprotokoll"), "audit-tab-log", "audit-panel-log"),
                    PageTab(CashAuditTab.SIGN_OFF, tr("Prüfvermerk"), "audit-tab-signoff", "audit-panel-signoff"),
                ),
            selected = CashAuditTab.JOURNAL,
            ariaLabel = tr("Bereiche der Kassenprüfung"),
        ) { tab, host ->
            if (rendered.add(tab)) {
                when (tab) {
                    CashAuditTab.JOURNAL -> renderJournal(host, grant)
                    CashAuditTab.ACCOUNTS -> renderAccounts(host, grant.id)
                    CashAuditTab.COST_CENTERS -> renderCostCenters(host, grant.id)
                    CashAuditTab.BANK -> renderBankLines(host, grant.id)
                    CashAuditTab.OPEN_ITEMS -> renderOpenItems(host, grant.id)
                    CashAuditTab.LOG -> renderAuditLog(host, grant.id)
                    CashAuditTab.SIGN_OFF -> renderSignOff(host, grant)
                }
            }
        }
    handle.select(CashAuditTab.JOURNAL)
}

private fun entryAmount(entry: CashAuditJournalEntryDto) =
    sumExact(
        entry.postings
            .filter {
                it.side == PostingSide.DEBIT
            }.map { it.amount },
    )

/**
 * A paged list: [load] returns the next page and whether there is more; "Mehr laden" appends to the same table. [cursor] state lives in the
 * caller.
 */
private fun <T> SimplePanel.pagedTable(
    caption: String,
    headers: List<TableHeader>,
    emptyText: String,
    load: suspend () -> Pair<List<T>, Boolean>?,
    renderRow: io.kvision.table.Row.(T) -> Unit,
) {
    val tableHost = vPanel(spacing = 6)
    val table = tableHost.masterTable(caption, headers)
    val status = tableHost.div(className = "text-muted small") { setAttribute("role", "status") }
    val more = actionButton(ActionIcon.NEXT, tr("Mehr laden"))
    more.hide()
    var count = 0

    fun next() {
        runGuardedAction(more) {
            val page = load() ?: return@runGuardedAction
            page.first.forEach { item -> table.row { renderRow(item) } }
            count += page.first.size
            status.content = if (count == 0) emptyText else ""
            if (page.second) more.show() else more.hide()
        }
    }
    more.onClick { next() }
    next()
}

private fun renderJournal(
    panel: SimplePanel,
    grant: MyCashAuditGrantDto,
) {
    panel.link(tr("Journal als CSV herunterladen"), url = "/api/cash-audit/${grant.id}/journal.csv", target = "_blank") {
        addCssClasses("small")
    }
    var query = CashAuditJournalQuery()
    panel.pagedTable(
        caption = tr("Journal"),
        headers =
            listOf(
                TableHeader(tr("Datum")),
                TableHeader(tr("Buchungstext")),
                TableHeader(tr("Beleg")),
                TableHeader(title = tr("Betrag"), numeric = true),
                TableHeader(tr("Stand")),
            ),
        emptyText = gettext("Keine Buchungen in diesem Jahr."),
        load = {
            guarded { rpcService<ICashAuditService>().auditJournalPage(grant.id, query) }?.let { page ->
                query = query.copy(afterDate = page.nextAfterDate, afterId = page.nextAfterId)
                page.entries to (page.nextAfterId != null)
            }
        },
    ) { entry ->
        textCell(trusted(formatDate(entry.entryDate)))
        val title = HeaderCell(scope = Scope.ROW) { addCssClass("fw-normal") }
        add(title)
        title.recordLink(entry.description, cashAuditJournalBase(grant.id), entry.id)
        textCell(entry.voucherReference)
        numCell { moneySpan(entryAmount(entry)) }
        cell { journalStateText(entry)?.let { stateText -> statusBadge(stateText, "secondary") } }
    }
}

private fun journalStateText(entry: CashAuditJournalEntryDto): String? =
    when {
        entry.reversedByEntryId != null -> gettext("Storniert")
        entry.reversalOfEntryId != null -> gettext("Storno")
        else -> null
    }

/** The detail page of one journal entry (read only). */
fun renderCashAuditEntryScreen(
    container: SimplePanel,
    grantId: String,
    entryId: String,
) {
    val root = container.dataScreenRoot()
    root.backButton(tr("Zur Übersicht")) { navigateTo(Routes.CASH_AUDIT) }
    root.h2(tr("Buchung")) { addCssClass("h5") }
    val host = root.vPanel(spacing = 6)
    AppScope.launch {
        val entry = guarded { rpcService<ICashAuditService>().auditJournalEntry(grantId, entryId) } ?: return@launch
        host.div(formatDate(entry.entryDate))
        host.untrustedDiv(entry.description)
        entry.voucherReference?.let { host.untrustedDiv(gettext("Beleg: %1", it)) }
        journalStateText(entry)?.let { stateText -> host.statusBadge(stateText, "secondary") }
        val table =
            host.masterTable(
                tr("Buchungszeilen"),
                listOf(
                    TableHeader(tr("Konto")),
                    TableHeader(title = tr("Soll"), numeric = true),
                    TableHeader(title = tr("Haben"), numeric = true),
                    TableHeader(tr("Sphäre")),
                    TableHeader(tr("Kostenstelle")),
                ),
            )
        entry.postings.forEach { posting ->
            table.row {
                textCell("${posting.accountNumber} ${posting.accountName}")
                numCell { if (posting.side == PostingSide.DEBIT) moneySpan(posting.amount) }
                numCell { if (posting.side == PostingSide.CREDIT) moneySpan(posting.amount) }
                textCell(posting.sphere?.let { trusted(sphereLabel(it)) })
                textCell(posting.costCenterName)
            }
        }
    }
}

private fun renderAccounts(
    panel: SimplePanel,
    grantId: String,
) {
    panel.pagedTable(
        caption = tr("Konten"),
        headers =
            listOf(
                TableHeader(tr("Konto")),
                TableHeader(tr("Name")),
                TableHeader(title = tr("Stand 01.01."), numeric = true),
                TableHeader(title = tr("Soll"), numeric = true),
                TableHeader(title = tr("Haben"), numeric = true),
                TableHeader(title = tr("Stand 31.12."), numeric = true),
            ),
        emptyText = gettext("Keine Konten."),
        load = { guarded { rpcService<ICashAuditService>().auditAccounts(grantId) }?.let { it to false } },
    ) { account ->
        textCell(account.accountNumber)
        textCell(account.name)
        numCell { moneySpan(account.openingBalance) }
        numCell { moneySpan(account.debitTotal) }
        numCell { moneySpan(account.creditTotal) }
        numCell { moneySpan(account.closingBalance) }
    }
}

private fun renderCostCenters(
    panel: SimplePanel,
    grantId: String,
) {
    panel.pagedTable(
        caption = tr("Kostenstellen"),
        headers =
            listOf(
                TableHeader(tr("Kürzel")),
                TableHeader(tr("Name")),
                TableHeader(title = tr("Soll"), numeric = true),
                TableHeader(title = tr("Haben"), numeric = true),
            ),
        emptyText = gettext("Keine Kostenstellen."),
        load = { guarded { rpcService<ICashAuditService>().auditCostCenters(grantId) }?.let { it to false } },
    ) { center ->
        textCell(center.code)
        textCell(center.name)
        numCell { moneySpan(center.debitTotal) }
        numCell { moneySpan(center.creditTotal) }
    }
}

private fun renderBankLines(
    panel: SimplePanel,
    grantId: String,
) {
    panel.p(tr("Name und Verwendungszweck der Gegenpartei werden nicht angezeigt.")) { addCssClasses("text-muted small") }
    var query = CashAuditPageQuery()
    panel.pagedTable<CashAuditBankLineDto>(
        caption = tr("Kontoauszüge"),
        headers =
            listOf(
                TableHeader(tr("Datum")),
                TableHeader(tr("Bankkonto")),
                TableHeader(title = tr("Betrag"), numeric = true),
                TableHeader(tr("Zuordnung")),
                TableHeader(tr("Beleg")),
            ),
        emptyText = gettext("Keine Kontobewegungen in diesem Jahr."),
        load = {
            guarded { rpcService<ICashAuditService>().auditBankLines(grantId, query) }?.let { page ->
                query = query.copy(afterDate = page.nextAfterDate, afterId = page.nextAfterId)
                page.lines to (page.nextAfterId != null)
            }
        },
    ) { line ->
        textCell(trusted(formatDate(line.bookingDate)))
        textCell(line.bankAccountLabel)
        numCell { moneySpan(line.amount) }
        textCell(trusted(if (line.assigned) gettext("Zugeordnet") else gettext("Nicht zugeordnet")))
        textCell(line.voucherReference)
    }
}

private fun renderOpenItems(
    panel: SimplePanel,
    grantId: String,
) {
    var query = CashAuditPageQuery()
    panel.pagedTable<CashAuditOpenItemDto>(
        caption = tr("Offene Posten"),
        headers =
            listOf(
                TableHeader(tr("Belegdatum")),
                TableHeader(tr("Fällig")),
                TableHeader(title = tr("Betrag"), numeric = true),
                TableHeader(title = tr("Restbetrag"), numeric = true),
                TableHeader(tr("Stand")),
                TableHeader(tr("Beleg")),
                TableHeader(tr("Gegenpartei")),
            ),
        emptyText = gettext("Keine offenen Posten."),
        load = {
            guarded { rpcService<ICashAuditService>().auditOpenItems(grantId, query) }?.let { page ->
                query = query.copy(afterDate = page.nextAfterDate, afterId = page.nextAfterId)
                page.items to (page.nextAfterId != null)
            }
        },
    ) { item ->
        textCell(trusted(formatDate(item.documentDate)))
        textCell(trusted(formatDate(item.dueDate)))
        numCell { moneySpan(item.amount) }
        numCell { moneySpan(item.remainingAmount) }
        textCell(trusted(openItemStatusLabel(item.status)))
        textCell(item.voucherReference)
        textCell(item.counterpartyLabel)
    }
}

private fun renderAuditLog(
    panel: SimplePanel,
    grantId: String,
) {
    renderChainCheck(panel, grantId)
    var query = CashAuditLogQuery()
    panel.pagedTable(
        caption = tr("Prüfprotokoll"),
        headers =
            listOf(
                TableHeader(title = tr("Nr."), numeric = true),
                TableHeader(tr("Zeitpunkt")),
                TableHeader(tr("Art")),
                TableHeader(tr("Aktion")),
                TableHeader(tr("Bezug")),
            ),
        emptyText = gettext("Keine Einträge."),
        load = {
            guarded { rpcService<ICashAuditService>().auditLog(grantId, query) }?.let { entries ->
                query = query.copy(beforeSequenceNumber = entries.lastOrNull()?.sequenceNumber)
                entries to (entries.size >= query.limit)
            }
        },
    ) { entry ->
        numCell(entry.sequenceNumber.toString())
        textCell(trusted(formatSystemDateTime(entry.occurredAt)))
        textCell(trusted(auditEntityTypeLabel(entry.entityType)))
        textCell(trusted(auditActionLabel(entry.action)))
        textCell(entry.reference)
    }
}

private fun renderChainCheck(
    panel: SimplePanel,
    grantId: String,
) {
    val row = panel.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    val button = row.actionButton(ActionIcon.VIEW, tr("Protokollkette prüfen"))
    val progress = row.div(className = "text-muted small")
    // Only the final sentence is announced; the running counter would be read on every step.
    val result = panel.div { setAttribute("role", "status") }
    button.onClick {
        runGuardedAction(button) {
            result.content = ""
            var cursor: Long? = null
            while (true) {
                val window =
                    guarded { rpcService<ICashAuditService>().verifyCashAuditChainWindow(grantId, cursor) } ?: return@runGuardedAction
                progress.content = gettext("%1 von %2 Einträgen geprüft", window.checked, window.total)
                when (window.outcome) {
                    CashAuditChainOutcome.OK -> {
                        result.content = gettext("Die Protokollkette ist in diesem Jahr unversehrt.")
                        break
                    }
                    CashAuditChainOutcome.BROKEN -> {
                        result.content = gettext("Die Protokollkette ist beschädigt. Bitte informieren Sie den Vorstand.")
                        break
                    }
                    CashAuditChainOutcome.IN_PROGRESS -> cursor = window.nextCursor
                }
            }
        }
    }
}

private fun renderSignOffResult(
    panel: Container,
    grant: MyCashAuditGrantDto,
) {
    val verdict = grant.signOffVerdict ?: return
    val at = grant.signedOffAt ?: return
    panel.div(gettext("Ihr Prüfvermerk vom %1: %2", formatDate(toOrganizationZone(at).date), cashAuditVerdictLabel(verdict))) {
        addCssClass("fw-bold")
    }
    grant.signOffNote?.let { panel.untrustedDiv(it) }
}

private fun renderSignOff(
    panel: SimplePanel,
    grant: MyCashAuditGrantDto,
) {
    if (grant.signOffVerdict != null) {
        renderSignOffResult(panel, grant)
        return
    }
    panel.p(tr("Den Prüfvermerk können Sie genau einmal abgeben. Danach ist er nicht mehr änderbar.")) {
        addCssClasses("text-muted small")
    }
    var verdict = CashAuditVerdict.NO_OBJECTION
    panel.segmentedRadioGroup(
        options = CashAuditVerdict.entries.map { SegmentOption(value = it, label = cashAuditVerdictLabel(it)) },
        selected = verdict,
        ariaLabel = tr("Ergebnis der Prüfung"),
    ) { verdict = it }
    val form = panel.lapisForm()
    val note =
        form.textAreaField(
            label = tr("Prüfvermerk"),
            rows = 6,
            required = true,
            requiredMessage = gettext("Bitte beschreiben Sie Ihr Prüfergebnis."),
            hint = gettext("Höchstens %1 Zeichen.", CashAuditRules.NOTE_MAX_LENGTH),
        )
    val gate = InlineConfirmGate()
    val openButton = newActionButton(ActionIcon.NEXT, tr("Prüfvermerk abgeben …"), ButtonStyle.PRIMARY)
    form.buttons(primary = openButton)
    val confirmHost = panel.vPanel(spacing = 6)
    openButton.onClick {
        if (!form.validateAndReport() || !gate.openConfirmation()) return@onClick
        openButton.disabled = true
        confirmHost.removeAll()
        confirmHost.div(tr("Der Vermerk ist endgültig.")) { addCssClasses("fw-bold text-danger") }
        val actions = confirmHost.buttonRow()
        val back = actions.actionButton(ActionIcon.CANCEL, tr("Abbrechen"))
        val submit = actions.actionButton(ActionIcon.APPROVE, tr("Prüfvermerk endgültig abgeben"), ButtonStyle.DANGER)
        back.onClick {
            if (gate.cancelConfirmation()) {
                confirmHost.removeAll()
                openButton.disabled = false
            }
        }
        submit.onClick {
            if (!gate.beginRequest()) return@onClick
            submit.disabled = true
            AppScope.launch {
                var succeeded = false
                try {
                    val input =
                        CashAuditSignOffInput(grantId = grant.id, version = grant.version, verdict = verdict, note = note.value)
                    val saved = guarded { rpcService<ICashAuditService>().submitCashAuditSignOff(input) }
                    if (saved != null) {
                        succeeded = true
                        notifySuccess(gettext("Der Prüfvermerk ist gespeichert."))
                        panel.removeAll()
                        renderSignOffResult(panel, saved)
                    }
                } finally {
                    gate.endRequest(succeeded)
                    submit.disabled = false
                }
            }
        }
    }
}
