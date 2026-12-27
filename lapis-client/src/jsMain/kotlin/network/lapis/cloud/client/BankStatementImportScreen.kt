package network.lapis.cloud.client

import io.kvision.core.Widget
import io.kvision.form.check.checkBox
import io.kvision.form.text.text
import io.kvision.form.upload.upload
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import io.kvision.table.Table
import io.kvision.table.cell
import io.kvision.table.row
import kotlinx.browser.window
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.BankStatementDonationAssignmentInput
import network.lapis.cloud.shared.domain.BankStatementFormat
import network.lapis.cloud.shared.domain.BankStatementImportDto
import network.lapis.cloud.shared.domain.BankStatementImportRejectionDto
import network.lapis.cloud.shared.domain.BankStatementImportResultDto
import network.lapis.cloud.shared.domain.BankStatementLineDto
import network.lapis.cloud.shared.domain.BankStatementLineQuery
import network.lapis.cloud.shared.domain.BankStatementLineStatus
import network.lapis.cloud.shared.domain.BankStatementMatchCandidateDto
import network.lapis.cloud.shared.domain.BankStatementRejectionCode
import network.lapis.cloud.shared.domain.DonorCategory
import network.lapis.cloud.shared.domain.ExternalDonorDto
import network.lapis.cloud.shared.domain.MemberSummaryDto
import network.lapis.cloud.shared.rpc.IAccountingService
import network.lapis.cloud.shared.rpc.IBankStatementService
import network.lapis.cloud.shared.rpc.IMemberService

private const val IMPORT_PAGE_SIZE = 20
private const val LINE_PAGE_SIZE = 50
private const val SEARCH_DEBOUNCE_MS = 300
private const val SEARCH_MIN_CHARS = 3

/** V1.9.355: the line page looks for its line (and the next open one) in at most this many pages of [BANK_LINE_SCAN_PAGE_SIZE] lines. */
internal const val BANK_LINE_SCAN_MAX_PAGES = 10
private const val BANK_LINE_SCAN_PAGE_SIZE = 200

private val OPEN_LINE_STATUSES =
    setOf(BankStatementLineStatus.UNMATCHED, BankStatementLineStatus.SUGGESTED, BankStatementLineStatus.AMBIGUOUS)

/** The result of an upload, handed once to the page of the new import (memory only, never storage or URL). */
internal object BankImportResultFlash {
    private var pending: BankStatementImportResultDto? = null

    fun put(result: BankStatementImportResultDto) {
        pending = result
    }

    /** The pending result of [importId] (once); a result of another import is dropped. */
    fun take(importId: String): BankStatementImportResultDto? {
        val result = pending
        pending = null
        return result?.takeIf { it.importId == importId }
    }
}

/**
 * V1.9.355: the next line that still waits for an assignment, in display order: the first open one after [currentId], else the first before it
 * (wrap around), else `null`. Pure.
 */
internal fun nextOpenLine(
    lines: List<BankStatementLineDto>,
    currentId: String,
): BankStatementLineDto? {
    val index = lines.indexOfFirst { it.id == currentId }
    val ordered = if (index < 0) lines else lines.drop(index + 1) + lines.take(index)
    return ordered.firstOrNull { it.id != currentId && it.status in OPEN_LINE_STATUSES }
}

private fun bankLineBase(importId: String): String = "${detailRoute(Routes.BANK_IMPORT, importId)}/lines"

/**
 * Welle V1.4.5.1.1 -- `/bank-import`, TREASURER/BOARD/ADMIN lesend, TREASURER/ADMIN buchend
 * ([BankStatementAuthzUi]). Master-detail (V1.9.355): the list of imports, one page per import (`/bank-import/:importId`) with its lines
 * and one page per line (`/bank-import/:importId/lines/:lineId`) with the assignment work. Old `?import=<uuid>` links are redirected in
 * `Routing.kt`. The upload area starts collapsed (Duarte: the assignment work is the main thing, not the upload).
 */
fun renderBankStatementImportScreen(container: SimplePanel) {
    val canWrite = BankStatementAuthzUi.canWrite(AppState.session?.role)
    val root = container.pageShell(PageWidth.WIDE, spacing = 14)
    // Zone 1 -- Kopfzeile: Seitenkopf (W5); der Upload-Knopf steht im Aktions-Slot der Titelzeile (V1.9.45, R36B). Ohne Schreibrecht steht
    // der Hinweis als Untertitel.
    val header =
        root.pageHeader(
            tr("Kontoauszüge"),
            subtitle = if (canWrite) null else tr("Sie sehen diese Seite mit Leserechten."),
            intro = PageIntros.forRoute(Routes.BANK_IMPORT),
        )
    val uploadHost = if (canWrite) root.simplePanel() else null
    val importsHost = root.vPanel(spacing = 4)
    val emptyHost = root.vPanel(spacing = 4)
    val loadMoreImportsButton = root.button(tr("Weitere Importe laden"), style = ButtonStyle.OUTLINESECONDARY) { hide() }

    var table: Table? = null
    var offset = 0
    var pages = 0
    var hasMore = false
    var generation = 0

    fun appendImport(import: BankStatementImportDto) {
        val target =
            table
                ?: importsHost
                    .masterTable(
                        tr("Kontoauszug-Importe"),
                        listOf(
                            TableHeader(title = tr("Datei")),
                            TableHeader(title = tr("Zeitraum")),
                            TableHeader(title = tr("Zeilen")),
                            TableHeader(title = tr("Importiert am")),
                        ),
                    ).also { table = it }
        val formatLabel =
            if (import.format == BankStatementFormat.CSV) {
                bankCsvDialectLabel(import.dialect)
            } else {
                bankStatementFormatLabel(import.format)
            }
        target.row {
            masterRow()
            cell {
                recordLink(import.fileName, Routes.BANK_IMPORT, import.id, depth = { pages })
                untrustedDiv(listOfNotNull(import.accountIbanMasked, formatLabel).joinToString(" · ")) {
                    addCssClasses("text-muted small")
                }
            }
            textCell(
                import.statementFrom
                    ?.let { from -> import.statementTo?.let { to -> gettext("%1 – %2", formatDate(from), formatDate(to)) } }
                    .orEmpty(),
            )
            textCell(gettext("%1 Zeilen, %2 automatisch gebucht", import.lineCount, import.autoPostedCount))
            cell {
                div(formatSystemDateTime(import.uploadedAt))
                import.uploadedByDisplayName?.let { name -> untrustedDiv(name) { addCssClasses("text-muted small") } }
            }
        }
    }

    suspend fun fetchPage(reset: Boolean): Boolean {
        if (reset) {
            offset = 0
            pages = 0
            hasMore = false
            table = null
            importsHost.removeAll()
            emptyHost.removeAll()
        }
        val claimed = ++generation
        val page =
            guarded { rpcService<IBankStatementService>().listImports(limit = IMPORT_PAGE_SIZE, offset = offset) } ?: return false
        if (claimed != generation) return false
        page.rows.forEach { appendImport(it) }
        offset += page.rows.size
        pages++
        hasMore = !(offset >= page.totalCount || page.rows.isEmpty())
        if (hasMore) loadMoreImportsButton.show() else loadMoreImportsButton.hide()
        if (offset == 0) {
            emptyHost.div(
                if (canWrite) {
                    tr("Noch keine Kontoauszüge importiert. Mit \"Kontoauszug hochladen\" laden Sie den ersten hoch.")
                } else {
                    tr("Noch keine Kontoauszüge importiert.")
                },
            ) { addCssClasses("text-muted small") }
        }
        return true
    }

    fun loadImports(reset: Boolean) {
        AppScope.launch {
            if (!fetchPage(reset) || !reset) return@launch
            restoreListDepth(
                base = Routes.BANK_IMPORT,
                screenCap = MASTER_DETAIL_MAX_RESTORE_PAGES,
                loadNextPage = { hasMore && fetchPage(false) },
                fallback = { importsHost.getElement() },
            )
        }
    }
    loadMoreImportsButton.onClick { loadImports(reset = false) }

    if (uploadHost != null) {
        var importForm: CollapsibleCreateFormController<Unit>? = null
        importForm =
            collapsibleCreateForm<Unit>(
                actionSlot = header.actionSlot,
                formHost = uploadHost,
                buttonLabel = tr("Kontoauszug hochladen"),
                formId = "lapis-create-bank-import",
                icon = ActionIcon.UPLOAD,
            ) { _, close ->
                // The frame lives inside the build lambda: collapsed, no empty box is left behind.
                val box = vPanel(spacing = 6) { addCssClasses("border rounded p-3") }
                renderUploadPanel(box, onUploadStarted = {}, collapse = close) { result ->
                    importForm?.close(force = true)
                    openImportedStatement(result)
                    loadImports(reset = true)
                }
            }
    }
    loadImports(reset = true)
}

/**
 * §5.4 -- nach einem erfolgreichen Upload: Sprung auf die Seite des neuen Imports, Filter auf "zu prüfen" vorgewählt (OF-4); die
 * Zusammenfassung zeigt dort einmal [BankImportResultFlash].
 */
private fun openImportedStatement(result: BankStatementImportResultDto) {
    BankImportResultFlash.put(result)
    val status =
        when {
            result.ambiguousCount > 0 -> BankStatementLineStatus.AMBIGUOUS
            result.unmatchedCount > 0 -> BankStatementLineStatus.UNMATCHED
            else -> null
        }
    val route = detailRoute(Routes.BANK_IMPORT, result.importId)
    navigateTo(if (status == null) route else "$route?status=${status.name}")
}

/** `/bank-import/:importId` (V1.9.355): the lines of one import, filters in the hash query. */
internal fun renderBankImportDetailScreen(
    container: SimplePanel,
    importId: String,
    hash: String = "#${detailRoute(Routes.BANK_IMPORT, importId)}",
) {
    val base = detailRoute(Routes.BANK_IMPORT, importId)
    val linesBase = bankLineBase(importId)
    val root = container.pageShell(PageWidth.WIDE, spacing = 14)
    root.overviewBackButton(Routes.BANK_IMPORT)
    val header = root.pageHeader(tr("Kontoauszug"))
    val resultBannerHost = root.vPanel(spacing = 4)
    BankImportResultFlash.take(importId)?.let { renderResultBanner(resultBannerHost, it) }
    val lockedBannerHost = root.vPanel()
    var lockedShown = 0

    var statusFilter = BankStatementLineStatus.entries.firstOrNull { it.name == parseHashQueryParam(hash, "status") }
    val includeNegative = parseHashQueryParam(hash, "neg") == "1"

    val filterRow = root.hPanel(spacing = 6) { addCssClasses("flex-wrap align-items-center") }
    val includeNonPositiveCheck = root.checkBox(value = includeNegative, label = tr("Auch Abbuchungen anzeigen"))
    val linesHost = root.vPanel(spacing = 8)
    val tableHost = linesHost.vPanel(spacing = 4)
    val loadMoreLinesButton = linesHost.button(tr("Weitere Zeilen laden"), style = ButtonStyle.OUTLINESECONDARY) { hide() }

    lateinit var lineTable: Table
    var offset = 0
    var pages = 0
    var hasMore = false
    // Each load claims the next generation before it suspends; a late answer of an older filter is dropped.
    var generation = 0

    fun writeQuery() {
        replaceListQuery(
            base,
            listOf("status" to statusFilter?.name, "neg" to if (includeNonPositiveCheck.value) "1" else null),
        )
    }

    suspend fun fetchPage(reset: Boolean): Boolean {
        if (reset) {
            offset = 0
            pages = 0
            hasMore = false
            tableHost.removeAll()
            loadMoreLinesButton.hide()
            lineTable =
                tableHost.masterTable(
                    tr("Zeilen des Kontoauszugs"),
                    listOf(
                        TableHeader(title = tr("Gegenpartei")),
                        TableHeader(title = tr("Buchungsdatum")),
                        TableHeader(title = tr("Betrag"), numeric = true),
                        TableHeader(title = tr("Verwendungszweck")),
                        TableHeader(title = tr("Status")),
                    ),
                )
        }
        val claimed = ++generation
        val page =
            guarded {
                rpcService<IBankStatementService>().listLines(
                    BankStatementLineQuery(
                        importId = importId,
                        status = statusFilter,
                        includeNonPositiveAmounts = includeNonPositiveCheck.value,
                        limit = LINE_PAGE_SIZE,
                        offset = offset,
                    ),
                )
            } ?: return false
        if (claimed != generation) return false
        page.rows.forEach { renderLineRow(lineTable, it, linesBase) { pages } }
        // V1.9.404: counted over the loaded rows; the banner of a fresh import carries the whole file's number.
        lockedShown = (if (reset) 0 else lockedShown) + page.rows.count { it.inLockedPeriod }
        lockedBannerHost.removeAll()
        if (lockedShown > 0) lockedBannerHost.div(lockedLinesText(lockedShown)) { addCssClasses("alert alert-warning small mb-0") }
        offset += page.rows.size
        pages++
        hasMore = !(offset >= page.totalCount || page.rows.isEmpty())
        if (hasMore) loadMoreLinesButton.show() else loadMoreLinesButton.hide()
        return true
    }

    fun loadLines(reset: Boolean) {
        AppScope.launch {
            if (!fetchPage(reset) || !reset) return@launch
            restoreListDepth(
                base = linesBase,
                screenCap = MASTER_DETAIL_MAX_RESTORE_PAGES,
                loadNextPage = { hasMore && fetchPage(false) },
                fallback = { linesHost.getElement() },
            )
        }
    }
    loadMoreLinesButton.onClick { loadLines(reset = false) }

    fun rebuildFilterRow() {
        filterRow.removeAll()
        val entries: List<Pair<BankStatementLineStatus?, String>> =
            listOf(null to tr("Alle")) + BankStatementLineStatus.entries.map { it to bankStatementLineStatusLabel(it) }
        entries.forEach { (status, label) ->
            val active = status == statusFilter
            val chip = filterRow.button(label, style = if (active) ButtonStyle.PRIMARY else ButtonStyle.OUTLINESECONDARY)
            chip.onClick {
                statusFilter = status
                resultBannerHost.removeAll()
                rebuildFilterRow()
                writeQuery()
                loadLines(reset = true)
            }
        }
    }
    rebuildFilterRow()
    // KVision's `subscribe` fires once on registration: without the guard every row would be loaded twice.
    var isInitialIncludeNonPositiveEvent = true
    includeNonPositiveCheck.subscribe {
        if (isInitialIncludeNonPositiveEvent) {
            isInitialIncludeNonPositiveEvent = false
            return@subscribe
        }
        writeQuery()
        loadLines(reset = true)
    }
    MasterDetailFocus.rememberQuery(
        base,
        listOfNotNull(statusFilter?.let { "status=${it.name}" }, if (includeNegative) "neg=1" else null).joinToString("&"),
    )
    loadLines(reset = true)
    // The file name for the header; the import may be older than the newest page, then the generic title stays alone.
    AppScope.launch {
        val imports = guarded { rpcService<IBankStatementService>().listImports(limit = BANK_LINE_SCAN_PAGE_SIZE) } ?: return@launch
        val import = imports.rows.firstOrNull { it.id == importId } ?: return@launch
        header.actionSlot.untrustedDiv(import.fileName) { addCssClasses("text-muted small") }
    }
}

/** Everything the page of one line needs. */
private class BankLineContext(
    val line: BankStatementLineDto,
    val lines: List<BankStatementLineDto>,
    val members: List<MemberSummaryDto>,
    val externalDonors: List<ExternalDonorDto>,
)

/** Pages through the lines of the import (display order) up to the total or the cap; `null` when [lineId] is not among them. */
private suspend fun scanBankLines(
    importId: String,
    lineId: String,
    includeNonPositive: Boolean,
): Pair<BankStatementLineDto, List<BankStatementLineDto>>? {
    val service = rpcService<IBankStatementService>()
    val lines = mutableListOf<BankStatementLineDto>()
    for (pageIndex in 0 until BANK_LINE_SCAN_MAX_PAGES) {
        val page =
            service.listLines(
                BankStatementLineQuery(
                    importId = importId,
                    includeNonPositiveAmounts = includeNonPositive,
                    limit = BANK_LINE_SCAN_PAGE_SIZE,
                    offset = lines.size,
                ),
            )
        lines += page.rows
        if (page.rows.isEmpty() || lines.size >= page.totalCount) break
    }
    val line = lines.firstOrNull { it.id == lineId } ?: return null
    return line to lines
}

/** `/bank-import/:importId/lines/:lineId` (V1.9.355): one line with the assignment workbench and the jump to the next open one. */
internal fun renderBankImportLineScreen(
    container: SimplePanel,
    importId: String,
    lineId: String,
) {
    val canWrite = BankStatementAuthzUi.canWrite(AppState.session?.role)
    val importRoute = detailRoute(Routes.BANK_IMPORT, importId)
    // The filter query of the import page (kept in memory by it): a shown debit stays reachable.
    val includeNonPositive = parseHashQueryParam("#" + MasterDetailFocus.listRoute(importRoute), "neg") == "1"
    var workbench: AssignmentWorkbenchHandle? = null
    var focusAfterReload = false
    var section: DataSection? = null
    val isDirty = { workbench?.isDirty?.invoke() == true }

    section =
        container.detailPage(
            listRoute = importRoute,
            backLabel = tr("Zur Importübersicht"),
            isDirty = isDirty,
            load = {
                scanBankLines(importId, lineId, includeNonPositive)?.let { (line, lines) ->
                    val assignable = canWrite && line.status in OPEN_LINE_STATUSES
                    BankLineContext(
                        line = line,
                        lines = lines,
                        members = if (assignable) guarded { rpcService<IMemberService>().listMembers() }.orEmpty() else emptyList(),
                        externalDonors =
                            if (assignable) {
                                guarded { rpcService<IAccountingService>().listExternalDonors(activeOnly = true) }.orEmpty()
                            } else {
                                emptyList()
                            },
                    )
                }
            },
        ) { body, context ->
            workbench = null
            val line = context.line
            body.pageHeader("${gettext("Zeile vom %1", formatDate(line.bookingDate))} – ${formatMoney(line.amount)}")
            val facts = body.vPanel(spacing = 4)
            facts.untrustedDiv(line.counterpartyName ?: "—") { addCssClass("fw-bold") }
            line.counterpartyIbanMasked?.let { facts.untrustedDiv(it) { addCssClasses("text-muted small") } }
            line.purpose?.let { facts.untrustedDiv(it) }
            line.matchExplanation?.let { facts.untrustedDiv(it) { addCssClasses("text-muted small") } }
            facts.hPanel(spacing = 6) {
                statusBadge(bankStatementLineStatusLabel(line.status), bankStatementLineStatusColor(line.status))
                if (line.inLockedPeriod) statusBadge(gettext("Gesperrter Zeitraum"), "warning")
            }

            val next = nextOpenLine(context.lines, line.id)
            val nextButton =
                next?.let { target ->
                    val button = body.button(tr("Nächste offene Zeile"), style = ButtonStyle.OUTLINESECONDARY)
                    button.onClick {
                        val route = detailRoute(bankLineBase(importId), target.id)
                        if (isDirty()) confirmDiscardInputs { navigateTo(route) } else navigateTo(route)
                    }
                    button
                }
            if (canWrite && line.status in OPEN_LINE_STATUSES) {
                val host = body.vPanel(spacing = 8)
                workbench =
                    renderAssignmentWorkbench(host, line, context.members, context.externalDonors) {
                        // No automatic jump: the page shows the result, the focus goes to the next step.
                        focusAfterReload = true
                        section?.reload()
                    }
                body.leaveGuard(isDirty)
            }
            if (focusAfterReload) {
                focusAfterReload = false
                val target = nextButton
                if (target != null) {
                    window.setTimeout({ target.focus() }, 0)
                } else {
                    window.setTimeout({
                        (container.getElement()?.querySelector(".$BACK_BUTTON_CLASS") as? org.w3c.dom.HTMLElement)?.focus()
                    }, 0)
                }
            }
        }
}

/** Rein, DOM-frei, testbar: die Adresse eines Imports ohne Id = die Liste. */
internal fun bankStatementImportHash(importId: String?): String =
    if (importId.isNullOrBlank()) "#${Routes.BANK_IMPORT}" else "#${detailRoute(Routes.BANK_IMPORT, importId)}"

internal fun renderUploadPanel(
    panel: SimplePanel,
    onUploadStarted: () -> Unit,
    collapse: ((saved: Boolean) -> Unit)? = null,
    onImported: (BankStatementImportResultDto) -> Unit,
): FormSnapshot {
    // W4c: der Upload ist ein [LapisForm]. Das rohe `Upload`-Control wird über `register` angemeldet (Muster `BackupScreen`): Hinweis-
    // und Fehlerslot stehen als GESCHWISTER hinter dem Control, nie darin.
    val form = panel.lapisForm()
    form.panel.p(
        // Die Grenze ist ein Platzhalter (nie eine Zahl im msgid) und kommt aus derselben Konstante wie die Vorprüfung.
        gettext(
            "CSV (Sparkassen-CAMT-Export, generischer Auffangdialekt) oder MT940, max. %1 MB.",
            (BankStatementHttp.MAX_UPLOAD_BYTES / (1024 * 1024)).toInt(),
        ),
    ) { addCssClasses("text-muted small") }
    val fileUpload = form.panel.upload(label = tr("Datei auswählen"))

    fun selectedNativeFile() = fileUpload.value?.firstOrNull()?.let { fileUpload.getNativeFile(it) }
    val fileField =
        form.register(
            fileUpload,
            label = tr("Datei auswählen"),
            required = true,
            requiredMessage = gettext("Bitte eine Datei auswählen."),
            rule = {
                val nativeFile = selectedNativeFile()
                if (nativeFile != null && exceedsBankStatementUploadLimit(nativeFile.size.toLong())) {
                    FieldCheck.Invalid(
                        resolvedAttributeText(
                            bankStatementRejectionMessage(
                                BankStatementImportRejectionDto(code = BankStatementRejectionCode.FILE_TOO_LARGE),
                            ),
                        ),
                    )
                } else {
                    FieldCheck.Ok
                }
            },
        )
    val uploadButton = newActionButton(ActionIcon.UPLOAD, tr("Hochladen"), ButtonStyle.PRIMARY)
    form.buttons(primary = uploadButton, cancel = collapse?.let { collapseCancelButton(it) })
    // Die Rohzeile eines abgelehnten Auszugs (enthält IBAN und Betrag) steht in einem gewöhnlichen Detailbereich, NICHT in der
    // Sammelfläche des Formulars: die ist eine `role="alert"`-Live-Region, und ein Screenreader läse Kontodaten unaufgefordert vor.
    val rawLineHost = panel.div { addCssClasses("text-muted small font-monospace") }
    uploadButton.onClick {
        // Spec H: das Ergebnis des vorigen Laufs wird VOR jedem Absenden geräumt -- auch vor einem, das schon an der Feldprüfung
        // scheitert (Datei zu groß): ein stehengelassenes Erfolgsbanner über einem gescheiterten Upload wäre dieselbe Lüge wie ein
        // grüner "gültig"-Zustand. Vorher lief das erst NACH bestandener Prüfung.
        onUploadStarted()
        rawLineHost.content = ""
        form.submit(uploadButton) {
            val nativeFile = selectedNativeFile() ?: return@submit
            val outcome =
                try {
                    BankStatementHttp.import(nativeFile)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Keine Antwort: der Server kann den Auszug bereits importiert haben -- das sagt die Meldung ehrlich.
                    form.showFormError(
                        gettext(
                            "Die Verbindung wurde unterbrochen, eine Antwort des Servers fehlt. Der Auszug wurde möglicherweise " +
                                "importiert -- prüfen Sie die Importliste, bevor Sie die Datei erneut hochladen.",
                        ),
                    )
                    return@submit
                }
            when (outcome) {
                is BankStatementImportOutcome.Success -> {
                    notifySuccess(tr("Auszug importiert."))
                    fileField.reset()
                    onImported(outcome.result)
                }
                is BankStatementImportOutcome.Rejected -> {
                    val rejection = outcome.rejection
                    form.showFormError(resolvedAttributeText(bankStatementRejectionMessage(rejection)))
                    // The excerpt is a line out of the uploaded file (untrusted): keep an injected catalog marker out of the DOM.
                    rejection.rawLineExcerpt?.let { rawLineHost.content = sanitizeUntrustedI18nText(gettext("Betroffene Zeile: %1", it)) }
                }
                is BankStatementImportOutcome.Other -> form.showFormError(resolvedAttributeText(outcome.message))
            }
        }
    }
    // The raw Upload control may not report its selection through the generic field value: the chosen file names are part of the snapshot.
    val fieldValues = form.snapshot()
    return FormSnapshot { fieldValues.values() + fileUpload.value?.map { it.name }.orEmpty() }
}

private fun renderResultBanner(
    host: SimplePanel,
    result: BankStatementImportResultDto,
) {
    val banner = host.div { addCssClasses("border rounded p-3 bg-body-tertiary") }
    banner.div(
        gettext(
            "%1 Zeilen -- %2 automatisch gebucht, %3 Vorschläge, %4 mehrdeutig, %5 nicht zugeordnet, %6 ignoriert, %7 bereits vorhanden.",
            result.lineCount,
            result.autoPostedCount,
            result.suggestedCount,
            result.ambiguousCount,
            result.unmatchedCount,
            result.ignoredCount,
            result.duplicateCount,
        ),
    ) { addCssClass("fw-bold") }
    if (result.lockedPeriodCount > 0) {
        banner.div(lockedLinesText(result.lockedPeriodCount)) { addCssClasses("text-danger small") }
    }
    // Review fix (MAJOR, Welle V1.4.5.1.1 Runde 2): rendered `result.warnings` directly -- raw,
    // untranslated German server prose (one variant even named the internal env var
    // `LAPIS_SECRET_ENCRYPTION_KEY` in the UI). The displayed message now always comes from
    // `warningCodes` via `bankStatementImportWarningMessage` (BankStatementLabels.kt), same split
    // `bankStatementRejectionMessage`/`BankStatementImportRejectionDto.detail` already established.
    if (result.warningCodes.isNotEmpty()) {
        val list = banner.div()
        result.warningCodes.forEach { code -> list.div(bankStatementImportWarningMessage(code)) { addCssClasses("text-muted small") } }
    }
}

private fun lockedLinesText(count: Int): String =
    ngettext(
        "%1 Zeile liegt in einem abgeschlossenen Geschäftsjahr und kann nicht mit ihrem Datum gebucht werden. Erfassen Sie den Betrag von Hand mit einem Datum in einem offenen Jahr und ignorieren Sie erst danach die Zeile.",
        "%1 Zeilen liegen in einem abgeschlossenen Geschäftsjahr und können nicht mit ihrem Datum gebucht werden. Erfassen Sie die Beträge von Hand mit einem Datum in einem offenen Jahr und ignorieren Sie erst danach die Zeilen.",
        count,
        count,
    )

private fun renderLineRow(
    table: Table,
    line: BankStatementLineDto,
    linesBase: String,
    depth: () -> Int,
) {
    table.row {
        masterRow()
        cell {
            recordLink(
                line.counterpartyName?.takeIf { it.isNotBlank() } ?: gettext("Zeile vom %1", formatDate(line.bookingDate)),
                linesBase,
                line.id,
                depth,
            )
            line.counterpartyIbanMasked?.let { masked -> untrustedDiv(masked) { addCssClasses("text-muted small") } }
        }
        textCell(trusted(dateToken(line.bookingDate)))
        textCell(formatMoney(line.amount))
        cell {
            untrustedDiv(line.purpose.orEmpty())
            // Known gap (Welle V1.4.5.1.1, see docs/features/bank-statement-import.adoc): `matchExplanation` is computed and persisted
            // server-side with dynamic data; a translatable replacement needs its own migration.
            line.matchExplanation?.let { explanation -> untrustedDiv(explanation) { addCssClasses("text-muted small") } }
        }
        cell {
            statusBadge(bankStatementLineStatusLabel(line.status), bankStatementLineStatusColor(line.status))
            if (line.inLockedPeriod) statusBadge(gettext("Gesperrter Zeitraum"), "warning")
        }
    }
}

/** V1.9.355: what a page needs from the workbench: whether the person typed something that a navigation would lose. */
internal class AssignmentWorkbenchHandle(
    val isDirty: () -> Boolean,
)

/**
 * Zuordnungs-Arbeitsflaeche fuer genau eine Zeile -- Vorschlaege ([IBankStatementService
 * .suggestMatches]), Freitextsuche ([IBankStatementService.searchAssignmentTargets], entprellt ab
 * [SEARCH_MIN_CHARS] Zeichen), Spendenzuordnung (K6: Mitglied ODER externer Spender, KEINE
 * `ANONYMOUS`-Kategorie -- OF-3, eine Ueberweisung von einem benannten Konto ist nie "ausdruecklich
 * anonym", `LedgerScreen.collectDonor()` schliesst dieselbe Kombination bereits aktiv aus), und
 * Ignorieren (Pflichtbegruendung, [confirmWithReasonDialog]).
 */
internal fun renderAssignmentWorkbench(
    host: SimplePanel,
    line: BankStatementLineDto,
    members: List<MemberSummaryDto>,
    externalDonors: List<ExternalDonorDto>,
    onChanged: () -> Unit,
): AssignmentWorkbenchHandle {
    host.removeAll()
    val panel = host.vPanel(spacing = 10) { addCssClasses("border rounded p-3") }
    panel.div(gettext("Zeile vom %1 -- %2", formatDate(line.bookingDate), formatMoney(line.amount))) { addCssClass("fw-bold") }

    // W4c: die Arbeitsfläche ist EIN [LapisForm] (gemeinsame Notiz, Spendenzuordnung, Ignorieren in der Gefahrenzone). Die Vorschläge und
    // die Freitextsuche stehen als Nicht-Felder dazwischen; die Suche ist ein Filter, kein Formularfeld.
    val form = panel.lapisForm()
    val body = form.panel
    val noteField = form.textField(label = tr("Notiz"))

    body.div(tr("Vorschläge")) { addCssClasses("fw-bold mt-2") }
    val suggestionsHost = body.vPanel(spacing = 4)
    suggestionsHost.div(tr("Lade Vorschläge …")) { addCssClasses("text-muted small") }

    fun renderCandidates(
        target: SimplePanel,
        candidates: List<BankStatementMatchCandidateDto>,
    ) {
        target.removeAll()
        if (candidates.isEmpty()) {
            target.div(tr("Keine Treffer.")) { addCssClasses("text-muted small") }
            return
        }
        candidates.forEach { candidate ->
            val row = target.hPanel(spacing = 8) { addCssClasses("align-items-center border-bottom py-1") }
            row.div(
                gettext(
                    "%1 -- %2, %3 – %4, %5",
                    candidate.memberDisplayName,
                    candidate.membershipTierName,
                    formatDate(candidate.periodStart),
                    formatDate(candidate.periodEnd),
                    formatMoney(candidate.amountDue),
                ),
            )
            val assignButton = row.button(tr("Diesem Beitrag zuordnen"), style = ButtonStyle.OUTLINESECONDARY)
            assignButton.onClick {
                // Ein Formularfehler eines früheren Versuchs ("Als Spende zuordnen" gescheitert) darf nicht über einer anderen, neuen
                // Aktion stehen bleiben.
                form.clearFormError()
                runGuardedAction(assignButton) {
                    val note = noteField.value.trim().takeIf { it.isNotBlank() }
                    guarded {
                        rpcService<IBankStatementService>().assignLineToContribution(
                            lineId = line.id,
                            contributionId = candidate.contributionId,
                            note = note,
                        )
                    } ?: return@runGuardedAction
                    notifySuccess(tr("Zeile zugeordnet."))
                    onChanged()
                }
            }
        }
    }

    // `suggestMatches` ist trotz des Namens ein Lesevorgang; der R29-Scanner kennt das Präfix "suggest" nicht als Lese-Präfix -- der Aufruf
    // läuft deshalb über `runGuardedAction(null)` (billiger und ehrlicher als eine Änderung des Scanners mitten in der Messung).
    runGuardedAction(null) {
        val suggestions = guarded { rpcService<IBankStatementService>().suggestMatches(line.id) } ?: emptyList()
        renderCandidates(suggestionsHost, suggestions)
    }

    body.div(tr("Freitextsuche")) { addCssClasses("fw-bold mt-2") }
    val searchInput = body.text(label = tr("Mitgliedsname oder Beitragssatz"))
    val searchResultsHost = body.vPanel(spacing = 4)
    var searchDebounceHandle: Int? = null
    var isInitialSearchEvent = true
    // Review fix (MINOR, Welle V1.4.5.1.1 Runde 2): `window.clearTimeout` only cancels a still-
    // PENDING debounce timer -- it cannot cancel a request that has already been sent and is now
    // in flight. Two searches fired close together ("Mül" then "Müller") can race on the network
    // (mobile latency, server load), and the SLOWER one used to win because `renderCandidates`
    // (:446) unconditionally replaces the panel's content with whatever answer arrives last,
    // regardless of arrival order -- same class of bug `lineLoadGeneration`/`importLoadGeneration`
    // above were introduced to close for `loadLines`/`renderImports`. Same fix shape: claim the
    // next generation synchronously (here: at debounce-fire time, since that's the actual dispatch
    // point), discard a response whose generation is no longer current.
    var searchGeneration = 0
    searchInput.subscribe { value ->
        if (isInitialSearchEvent) {
            isInitialSearchEvent = false
            return@subscribe
        }
        searchDebounceHandle?.let { window.clearTimeout(it) }
        val term = value.orEmpty().trim()
        if (term.length < SEARCH_MIN_CHARS) {
            // Review fix (MINOR, Runde 3): also bump the generation here, not just in the
            // setTimeout branch below -- otherwise a still-in-flight request from a longer term
            // (fired before the user backspaced below SEARCH_MIN_CHARS) arrives after this branch
            // has already cleared the list and renders its stale results into what the input now
            // shows as an empty/too-short search.
            ++searchGeneration
            searchResultsHost.removeAll()
            return@subscribe
        }
        searchDebounceHandle =
            window.setTimeout({
                val generation = ++searchGeneration
                AppScope.launch {
                    val results = guarded { rpcService<IBankStatementService>().searchAssignmentTargets(term, limit = 20) } ?: emptyList()
                    if (generation != searchGeneration) return@launch
                    renderCandidates(searchResultsHost, results)
                }
            }, SEARCH_DEBOUNCE_MS)
    }

    body.div(tr("Als Spende zuordnen")) { addCssClasses("fw-bold mt-2") }
    val donorTypeField =
        form.selectField(
            label = tr("Spendertyp"),
            options = listOf("MEMBER" to tr("Mitglied"), "EXTERNAL" to tr("Externer Spender")),
            value = "MEMBER",
            // Ohne leere Option nie leer: `required` wäre nur Schein und ließe die Kennzeichnung kippen -- `decideRequiredMarking` sähe
            // "1 von 5 Feldern Pflicht" und setzte den Stern AUSGERECHNET an den vorbelegten Spendertyp, während Mitglied und
            // Spenderkategorie (die per Querregel blockieren) ohne Stern blieben, unter einer sichtbaren "Pflichtfeld"-Legende. Die
            // Pflicht der Folgefelder sagt ihr Hinweis; ohne Pflichtfeld gibt es weder Stern noch Legende.
            required = false,
        )
    // Die Auswahlfelder des Spenderblocks werden über ihren CONTAINER ein-/ausgeblendet (`LapisField.setVisible` kann nur Text); ihre
    // Pflicht gilt nur beim passenden Spendertyp -- deshalb Querregeln (Sammelfläche) statt `required`, sonst blockierte ein
    // unsichtbares Pflichtfeld das Absenden.
    val memberDonorPanel = body.vPanel(spacing = 4)
    val donorRequiredHint = tr("Pflichtangabe für diesen Spendertyp.")
    val memberField =
        form.searchableSelectField(
            label = tr("Mitglied"),
            options = untrustedOptions(members.map { it.id to it.displayName }),
            hint = donorRequiredHint,
            host = memberDonorPanel,
        )
    val naturalPersonFirst =
        listOf(DonorCategory.GERMAN_NATURAL_PERSON, DonorCategory.EU_NATURAL_PERSON, DonorCategory.NON_EU_FOREIGN_NATURAL_PERSON)
    // OF-3: ANONYMOUS bewusst NICHT in dieser Liste -- siehe Funktions-KDoc.
    val donorCategoryOrder = naturalPersonFirst + (DonorCategory.entries - naturalPersonFirst.toSet() - DonorCategory.ANONYMOUS)
    val donorCategoryOptions =
        listOf("" to tr("-- Spenderkategorie wählen --")) + donorCategoryOrder.map { it.name to donorCategoryLabel(it) }
    val donorCategoryField =
        form.selectField(
            label = tr("Spenderkategorie"),
            options = donorCategoryOptions,
            value = "",
            hint = donorRequiredHint,
            host = memberDonorPanel,
        )
    val externalDonorPanel = body.vPanel(spacing = 4)
    val externalField =
        form.searchableSelectField(
            label = tr("Externer Spender"),
            options = untrustedOptions(externalDonors.map { it.id to it.displayName }),
            hint = donorRequiredHint,
            host = externalDonorPanel,
        )

    fun applyDonorGating(choice: String?) {
        if (choice == "MEMBER") memberDonorPanel.show() else memberDonorPanel.hide()
        if (choice == "EXTERNAL") externalDonorPanel.show() else externalDonorPanel.hide()
    }
    applyDonorGating(donorTypeField.value)
    donorTypeField.subscribe { applyDonorGating(it) }
    val donorWidgets = listOf(donorTypeField, memberField, donorCategoryField, externalField).mapNotNull { it.control.input as? Widget }
    form.crossFieldRule(focusOn = memberField.control.input as? Widget, watch = donorWidgets) {
        if (donorTypeField.value == "MEMBER" && (memberField.value.isBlank() || donorCategoryField.value.isBlank())) {
            FieldCheck.Invalid(gettext("Bitte Mitglied und Spenderkategorie wählen."))
        } else {
            FieldCheck.Ok
        }
    }
    form.crossFieldRule(focusOn = externalField.control.input as? Widget, watch = donorWidgets) {
        if (donorTypeField.value == "EXTERNAL" && externalField.value.isBlank()) {
            FieldCheck.Invalid(gettext("Bitte einen externen Spender wählen."))
        } else {
            FieldCheck.Ok
        }
    }

    val assignDonationButton = Button(tr("Als Spende zuordnen"), style = ButtonStyle.OUTLINESECONDARY)
    // "Zeile ignorieren" ist unumkehrbar: eigene Gefahrenzone UNTER der Knopfzeile.
    val ignoreButton = Button(tr("Zeile ignorieren"), style = ButtonStyle.DANGER)
    form.buttons(primary = assignDonationButton, destructive = ignoreButton)

    assignDonationButton.onClick {
        form.submit(assignDonationButton) {
            val note = noteField.value.trim().takeIf { it.isNotBlank() }
            val input =
                when (donorTypeField.value) {
                    "MEMBER" -> {
                        val category = runCatching { DonorCategory.valueOf(donorCategoryField.value) }.getOrNull()
                        if (memberField.value.isBlank() || category == null) {
                            null
                        } else {
                            BankStatementDonationAssignmentInput(donorMemberId = memberField.value, donorCategory = category, note = note)
                        }
                    }
                    "EXTERNAL" -> {
                        val externalId = externalField.value.takeIf { it.isNotBlank() }
                        if (externalId == null) {
                            null
                        } else {
                            val donor = externalDonors.firstOrNull { it.id == externalId }
                            BankStatementDonationAssignmentInput(
                                externalDonorId = externalId,
                                donorCategory = donor?.donorCategory ?: DonorCategory.GERMAN_COMPANY_OR_ORGANIZATION,
                                note = note,
                            )
                        }
                    }
                    else -> null
                }
            if (input != null) {
                guarded { rpcService<IBankStatementService>().assignLineToDonation(lineId = line.id, input = input) } ?: return@submit
                notifySuccess(tr("Zeile als Spende zugeordnet."))
                onChanged()
            }
        }
    }

    ignoreButton.onClick {
        confirmWithReasonDialog(
            title = tr("Zeile ignorieren"),
            message = tr("Diese Zeile wird als ignoriert markiert und aus der weiteren Zuordnungsarbeit entfernt."),
            dangerNote = tr("Diese Aktion ist unumkehrbar -- eine Korrektur ist danach nur per Storno in der Buchhaltung möglich."),
            reasonLabel = tr("Begründung"),
            reasonRequired = true,
            confirmLabel = tr("Zeile ignorieren"),
        ) { reason ->
            runGuardedAction(ignoreButton) {
                guarded { rpcService<IBankStatementService>().ignoreLine(lineId = line.id, reason = reason.orEmpty()) }
                    ?: return@runGuardedAction
                notifySuccess(tr("Zeile ignoriert."))
                onChanged()
            }
        }
    }
    // The free-text search is a filter, not input that a navigation would lose: only the registered fields count.
    val snapshot = form.snapshot()
    val initial = snapshot.values()
    return AssignmentWorkbenchHandle { snapshot.values() != initial }
}
