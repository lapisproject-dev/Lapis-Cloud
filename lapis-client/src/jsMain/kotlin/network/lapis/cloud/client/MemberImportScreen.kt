package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.form.upload.upload
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import kotlinx.browser.window
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.MemberImportAnalysisDto
import network.lapis.cloud.shared.domain.MemberImportCheckDto
import network.lapis.cloud.shared.domain.MemberImportDateFormat
import network.lapis.cloud.shared.domain.MemberImportErrorCode
import network.lapis.cloud.shared.domain.MemberImportField
import network.lapis.cloud.shared.domain.MemberImportHint
import network.lapis.cloud.shared.domain.MemberImportLimits
import network.lapis.cloud.shared.domain.MemberImportMappingDto
import network.lapis.cloud.shared.domain.MemberImportRowError
import network.lapis.cloud.shared.domain.MemberImportRowResultDto
import network.lapis.cloud.shared.domain.MemberImportTargetStatuses
import network.lapis.cloud.shared.domain.MemberStatus

/** Rows shown on screen; the downloadable report always holds every row. */
internal const val MEMBER_IMPORT_SHOWN_ROWS = 500

/**
 * V1.9.401 -- `/members/import`, ADMIN only, reached from the member administration. One page with three sections: file, column mapping,
 * check report; then the result. Nothing is written before the confirm dialog, and the server stores nothing of the file.
 */
fun renderMemberImportScreen(container: SimplePanel) {
    val root = container.pageShell(PageWidth.WIDE, spacing = 14)
    root.pageHeader(
        tr("Mitglieder importieren"),
        subtitle = tr("Importieren Sie Mitglieder aus einer CSV-Datei. Vor dem Import sehen Sie einen Prüfbericht."),
    )

    val fileSection = root.vPanel(spacing = 6)
    fileSection.h2(tr("1. Datei")) { addCssClass("h5") }
    val upload = fileSection.upload(label = tr("CSV-Datei"), multiple = false)
    upload.input.setAttribute("accept", ".csv,.txt,text/csv,text/plain")
    fileSection.div(
        tr("CSV mit Kopfzeile, höchstens 5 MiB und 10000 Zeilen. Excel-Dateien bitte zuerst als CSV speichern."),
    ) { addCssClasses("text-muted small") }
    val analyseButton = fileSection.actionButton(ActionIcon.UPLOAD, tr("Datei analysieren"), style = ButtonStyle.PRIMARY)

    val message =
        root.div {
            addCssClasses("alert alert-warning")
            setAttribute("role", "alert")
        }
    val mappingSection = root.vPanel(spacing = 6)
    val reportSection = root.vPanel(spacing = 8)

    fun showMessage(text: String?) {
        if (text == null) {
            message.content = ""
            message.hide()
        } else {
            message.content = text
            message.show()
        }
    }
    showMessage(null)

    var file: org.w3c.files.File? = null
    var previousHeaders: List<String>? = null
    var previousChoices: MappingChoices? = null

    fun selectedFile(): org.w3c.files.File? = upload.value?.firstOrNull()?.let { upload.getNativeFile(it) }

    // A different file invalidates everything that was derived from the old one.
    var initialUploadEvent = true
    upload.subscribe {
        if (initialUploadEvent) {
            initialUploadEvent = false
            return@subscribe
        }
        mappingSection.removeAll()
        reportSection.removeAll()
        showMessage(null)
    }

    analyseButton.onClick {
        val chosen = selectedFile()
        if (chosen == null) {
            showMessage(gettext("Bitte zuerst eine Datei auswählen."))
            return@onClick
        }
        if (chosen.size.toLong() > MemberImportLimits.MAX_BYTES) {
            showMessage(gettext("Die Datei ist zu groß (maximal 5 MiB)."))
            return@onClick
        }
        showMessage(null)
        analyseButton.disabled = true
        AppScope.launch {
            when (val outcome = MemberImportHttp.analyse(chosen)) {
                is MemberImportHttp.Outcome.Error -> showMessage(outcome.message)
                is MemberImportHttp.Outcome.Ok -> {
                    file = chosen
                    val analysis = outcome.value
                    // Keep the choices of an earlier attempt when the columns are the same.
                    val choices =
                        previousChoices?.takeIf { previousHeaders == analysis.headers } ?: MappingChoices.suggested(analysis)
                    previousHeaders = analysis.headers
                    previousChoices = choices
                    reportSection.removeAll()
                    renderMapping(
                        host = mappingSection,
                        analysis = analysis,
                        choices = choices,
                        onChanged = { reportSection.removeAll() },
                        onCheck = { mapping, button ->
                            runCheck(
                                file = file ?: return@renderMapping,
                                mapping = mapping,
                                button = button,
                                report = reportSection,
                                mappingSection = mappingSection,
                                showMessage = ::showMessage,
                            )
                        },
                    )
                }
            }
            analyseButton.disabled = false
        }
    }
}

/** The user's current choices; mutable so they survive a second analysis of a file with the same header. */
internal class MappingChoices(
    val columns: MutableMap<MemberImportField, Int>,
    val statusValues: MutableMap<String, MemberStatus?>,
    var statusForAllRows: MemberStatus?,
    var dateFormat: MemberImportDateFormat,
) {
    fun toDto(analysis: MemberImportAnalysisDto): MemberImportMappingDto {
        val statusColumn = columns[MemberImportField.STATUS]
        val values = statusColumn?.let { analysis.columnValues[it] }.orEmpty()
        return MemberImportMappingDto(
            columns = columns.toMap(),
            statusValues = values.associateWith { statusValues[it] },
            statusForAllRows = if (statusColumn == null) statusForAllRows else null,
            dateFormat = dateFormat,
            separator = analysis.separator,
            encoding = analysis.encoding,
        )
    }

    companion object {
        fun suggested(analysis: MemberImportAnalysisDto): MappingChoices =
            MappingChoices(
                columns = analysis.suggestedMapping.toMutableMap(),
                statusValues = analysis.suggestedStatusValues.toMutableMap(),
                statusForAllRows = null,
                dateFormat = MemberImportDateFormat.DMY_DOT,
            )
    }
}

internal fun memberImportFieldLabel(field: MemberImportField): String =
    when (field) {
        MemberImportField.FIRST_NAME -> gettext("Vorname")
        MemberImportField.LAST_NAME -> gettext("Nachname")
        MemberImportField.NAME_AFFIX -> gettext("Namenszusatz")
        MemberImportField.FULL_NAME -> gettext("Vollständiger Name")
        MemberImportField.COMPANY -> gettext("Firma")
        MemberImportField.TITLE -> gettext("Titel")
        MemberImportField.EMAIL -> gettext("E-Mail (Pflicht)")
        MemberImportField.STATUS -> gettext("Status")
        MemberImportField.JOINED_AT -> gettext("Eintrittsdatum (Pflicht)")
        MemberImportField.DATE_OF_BIRTH -> gettext("Geburtsdatum")
        MemberImportField.STREET -> gettext("Straße")
        MemberImportField.HOUSE_NUMBER -> gettext("Hausnummer")
        MemberImportField.POSTAL_CODE -> gettext("Postleitzahl")
        MemberImportField.CITY -> gettext("Ort")
        MemberImportField.COUNTRY -> gettext("Land")
        MemberImportField.NATIONALITY -> gettext("Staatsangehörigkeit")
        MemberImportField.EXTERNAL_REFERENCE -> gettext("Personennummer")
        MemberImportField.REGIONAL_CHAPTER -> gettext("Landesverband")
    }

private fun dateFormatLabel(format: MemberImportDateFormat): String =
    when (format) {
        MemberImportDateFormat.DMY_DOT -> gettext("Tag.Monat.Jahr (31.12.2020)")
        MemberImportDateFormat.ISO -> gettext("Jahr-Monat-Tag (2020-12-31)")
        MemberImportDateFormat.DMY_SLASH -> gettext("Tag/Monat/Jahr (31/12/2020)")
    }

private fun renderMapping(
    host: SimplePanel,
    analysis: MemberImportAnalysisDto,
    choices: MappingChoices,
    onChanged: () -> Unit,
    onCheck: (MemberImportMappingDto, Button) -> Unit,
) {
    host.removeAll()
    host.stepHeading(tr("2. Zuordnung"))
    host.div(
        ngettext("%1 Datenzeile gefunden.", "%1 Datenzeilen gefunden.", analysis.rowCount, analysis.rowCount),
    ) { setAttribute("role", "status") }
    if (analysis.encodingGuessed) {
        host.div(
            tr("Die Datei ist nicht in UTF-8 gespeichert und wurde als Windows-1252 gelesen. Bitte prüfen Sie die Umlaute."),
        ) { addCssClasses("text-muted small") }
    }

    val form = host.lapisForm()
    val columnOptions =
        listOf("" to gettext("Nicht übernehmen")) +
            untrustedOptions(analysis.headers.mapIndexed { index, header -> index.toString() to "${index + 1}: $header" })
    val statusHost = SimplePanel()

    fun statusOptions(emptyLabel: String): List<Pair<String, String>> =
        listOf("" to emptyLabel) + MemberImportTargetStatuses.ALL.map { it.name to memberStatusLabel(it) }

    fun renderStatusChoices() {
        statusHost.removeAll()
        val column = choices.columns[MemberImportField.STATUS]
        val statusForm = statusHost.lapisForm()
        if (column == null) {
            val field =
                statusForm.selectField(
                    label = gettext("Status für alle Zeilen"),
                    options = statusOptions(gettext("Bitte wählen")),
                    value = choices.statusForAllRows?.name.orEmpty(),
                )
            field.subscribe { value ->
                val status = MemberStatus.entries.firstOrNull { it.name == value }
                if (status != choices.statusForAllRows) {
                    choices.statusForAllRows = status
                    onChanged()
                }
            }
        } else {
            val values = analysis.columnValues[column]
            if (values == null) {
                statusHost.div(gettext("Die Status-Spalte enthält mehr als 50 verschiedene Werte.")) { addCssClasses("text-danger") }
            } else {
                values.forEach { value ->
                    val shown = if (value.isEmpty()) gettext("(leer)") else sanitizeUntrustedI18nText(value)
                    val field =
                        statusForm.selectField(
                            label = gettext("Status für „%1“", shown),
                            options = statusOptions(gettext("Zeile nicht übernehmen")),
                            value = choices.statusValues[value]?.name.orEmpty(),
                        )
                    field.subscribe { chosen ->
                        val status = MemberStatus.entries.firstOrNull { it.name == chosen }
                        if (status != choices.statusValues[value]) {
                            choices.statusValues[value] = status
                            onChanged()
                        }
                    }
                }
            }
        }
        statusForm.finish()
    }

    MemberImportField.entries.forEach { field ->
        val select =
            form.selectField(
                label = memberImportFieldLabel(field),
                options = columnOptions,
                value = choices.columns[field]?.toString().orEmpty(),
            )
        select.subscribe { value ->
            val index = value.toIntOrNull()
            if (index != choices.columns[field]) {
                if (index == null) choices.columns.remove(field) else choices.columns[field] = index
                if (field == MemberImportField.STATUS) renderStatusChoices()
                onChanged()
            }
        }
    }
    val dateSelect =
        form.selectField(
            label = gettext("Datumsformat"),
            options = MemberImportDateFormat.entries.map { it.name to dateFormatLabel(it) },
            value = choices.dateFormat.name,
        )
    dateSelect.subscribe { value ->
        val format = MemberImportDateFormat.entries.firstOrNull { it.name == value } ?: return@subscribe
        if (format != choices.dateFormat) {
            choices.dateFormat = format
            onChanged()
        }
    }
    form.finish()
    host.add(statusHost)
    renderStatusChoices()
    val checkButton = host.actionButton(ActionIcon.VIEW, tr("Prüfbericht erstellen"), style = ButtonStyle.PRIMARY)
    checkButton.onClick { onCheck(choices.toDto(analysis), checkButton) }
}

/**
 * Adds the heading of a section that just appeared and moves the focus to it, so keyboard and screen reader users follow the step. The hook
 * is registered before the widget is added.
 */
private fun SimplePanel.stepHeading(title: String) {
    val heading = Tag(TAG.H2, content = title, className = "h5")
    heading.setAttribute("tabindex", "-1")
    addWithLifecycle(heading, onInsert = { vnode -> window.setTimeout({ (vnode.elm as? org.w3c.dom.HTMLElement)?.focus() }, 0) })
}

private fun runCheck(
    file: org.w3c.files.File,
    mapping: MemberImportMappingDto,
    button: Button,
    report: SimplePanel,
    mappingSection: SimplePanel,
    showMessage: (String?) -> Unit,
) {
    showMessage(null)
    button.disabled = true
    AppScope.launch {
        when (val outcome = MemberImportHttp.check(file, mapping)) {
            is MemberImportHttp.Outcome.Error -> {
                report.removeAll()
                showMessage(outcome.message)
            }
            is MemberImportHttp.Outcome.Ok ->
                renderReport(
                    host = report,
                    check = outcome.value,
                    onApply = { applyButton ->
                        applyButton.disabled = true
                        AppScope.launch {
                            when (val applied = MemberImportHttp.apply(file, mapping, outcome.value.planToken)) {
                                is MemberImportHttp.Outcome.Error -> {
                                    showMessage(applied.message)
                                    // A changed plan needs a new check; the old report must not be applied again.
                                    if (applied.code == MemberImportErrorCode.PLAN_CHANGED) report.removeAll()
                                    applyButton.disabled = false
                                }
                                is MemberImportHttp.Outcome.Ok -> {
                                    showMessage(null)
                                    mappingSection.removeAll()
                                    report.removeAll()
                                    report.stepHeading(tr("Ergebnis"))
                                    val created = applied.value.createdCount
                                    val text = ngettext("%1 Person wurde importiert.", "%1 Personen wurden importiert.", created, created)
                                    report.div(text) { setAttribute("role", "status") }
                                    statusBreakdownLines(applied.value.createdByStatus).forEach { report.div(it) }
                                    report.backButton(tr("Zur Mitgliederverwaltung")) { navigateTo(Routes.MEMBERS) }
                                    notifySuccess(text)
                                }
                            }
                        }
                    },
                )
        }
        button.disabled = false
    }
}

internal fun statusBreakdownLines(byStatus: Map<MemberStatus, Int>): List<String> =
    MemberImportTargetStatuses.ALL.mapNotNull { status ->
        val count = byStatus[status] ?: 0
        if (count == 0) {
            null
        } else {
            when (status) {
                MemberStatus.ACTIVE -> ngettext("%1 aktives Mitglied", "%1 aktive Mitglieder", count, count)
                MemberStatus.FRIEND -> ngettext("%1 Freund", "%1 Freunde", count, count)
                MemberStatus.DONOR -> ngettext("%1 Spender", "%1 Spender", count, count)
                else -> ngettext("%1 ausgetretenes Mitglied", "%1 ausgetretene Mitglieder", count, count)
            }
        }
    }

internal fun memberImportRowErrorText(error: MemberImportRowError): String =
    when (error) {
        MemberImportRowError.CONTROL_CHARACTER -> gettext("Unzulässige Steuerzeichen oder Zeilenumbruch in einem Feld")
        MemberImportRowError.WRONG_COLUMN_COUNT -> gettext("Falsche Anzahl von Spalten")
        MemberImportRowError.FIELD_TOO_LONG -> gettext("Wert zu lang oder unzulässig")
        MemberImportRowError.MISSING_EMAIL -> gettext("E-Mail fehlt")
        MemberImportRowError.INVALID_EMAIL -> gettext("E-Mail ist ungültig")
        MemberImportRowError.DUPLICATE_EMAIL_IN_FILE -> gettext("E-Mail kommt in der Datei mehrfach vor")
        MemberImportRowError.DUPLICATE_EXTERNAL_REF_IN_FILE -> gettext("Personennummer kommt in der Datei mehrfach vor")
        MemberImportRowError.ALREADY_PRESENT_EMAIL -> gettext("E-Mail ist bereits vorhanden")
        MemberImportRowError.ALREADY_PRESENT_EXTERNAL_REF -> gettext("Personennummer ist bereits vorhanden")
        MemberImportRowError.STATUS_NOT_MAPPED -> gettext("Status wird nicht übernommen")
        MemberImportRowError.MISSING_JOINED_AT -> gettext("Eintrittsdatum fehlt")
        MemberImportRowError.UNPARSEABLE_JOINED_AT -> gettext("Eintrittsdatum ist nicht lesbar")
        MemberImportRowError.JOINED_AT_IN_FUTURE -> gettext("Eintrittsdatum liegt in der Zukunft")
        MemberImportRowError.UNPARSEABLE_DATE_OF_BIRTH -> gettext("Geburtsdatum ist nicht lesbar")
        MemberImportRowError.DATE_OF_BIRTH_IN_FUTURE -> gettext("Geburtsdatum liegt in der Zukunft")
        MemberImportRowError.DISPLAY_NAME_BLANK -> gettext("Name fehlt")
        MemberImportRowError.UNKNOWN_REGIONAL_CHAPTER -> gettext("Landesverband ist unbekannt")
    }

private fun hintText(hint: MemberImportHint): String =
    when (hint) {
        MemberImportHint.COUNTRY_NOT_RECOGNISED -> gettext("Land nicht erkannt, bleibt leer")
        MemberImportHint.NATIONALITY_NOT_RECOGNISED -> gettext("Staatsangehörigkeit nicht erkannt, bleibt leer")
        MemberImportHint.POSSIBLE_DUPLICATE_NAME_AND_BIRTHDATE -> gettext("Möglicherweise doppelt: gleicher Name und Geburtsdatum")
        MemberImportHint.CAN_SIGN_IN_LATER -> gettext("Kann sich später anmelden")
    }

private fun rowNote(row: MemberImportRowResultDto): String {
    val error = row.error ?: return row.hints.joinToString("; ") { hintText(it) }
    val column = row.column ?: return memberImportRowErrorText(error)
    return gettext("%1 (Feld: %2)", memberImportRowErrorText(error), memberImportFieldLabel(column))
}

/** The downloadable report: line number, outcome, reason and field only -- never a name or an address. */
internal fun memberImportReportCsv(
    rows: List<MemberImportRowResultDto>,
    header: List<String>,
    createdLabel: String,
    skippedLabel: String,
    reason: (MemberImportRowResultDto) -> String,
    field: (MemberImportField) -> String,
): String {
    val lines =
        rows.map { row ->
            listOf(
                row.recordNumber.toString(),
                if (row.create) createdLabel else skippedLabel,
                reason(row),
                row.column?.let(field).orEmpty(),
            )
        }
    return CSV_BOM + (listOf(header) + lines).joinToString("\r\n") { cells -> cells.joinToString(";") { guardedCsvCell(it) } } + "\r\n"
}

/** [csvCell] plus the formula guard of the server's `SpreadsheetCsv` (same trigger set). */
internal fun guardedCsvCell(value: String): String =
    if (value.isNotEmpty() && value[0] in "=+-@\t\r") "\"'${value.replace("\"", "\"\"")}\"" else csvCell(value)

private fun renderReport(
    host: SimplePanel,
    check: MemberImportCheckDto,
    onApply: (Button) -> Unit,
) {
    host.removeAll()
    host.stepHeading(tr("3. Prüfbericht"))
    host.div(
        ngettext("%1 Person wird importiert.", "%1 Personen werden importiert.", check.createCount, check.createCount),
    ) {
        addCssClass("fw-bold")
        setAttribute("role", "status")
    }
    host.div(ngettext("%1 Zeile wird nicht übernommen.", "%1 Zeilen werden nicht übernommen.", check.skipCount, check.skipCount))
    statusBreakdownLines(check.createdByStatus).forEach { host.div(it) }
    if (check.chaptersExist && check.withoutChapterCount > 0) {
        host.div(
            ngettext(
                "%1 Person wird ohne Landesverband angelegt.",
                "%1 Personen werden ohne Landesverband angelegt.",
                check.withoutChapterCount,
                check.withoutChapterCount,
            ),
        ) { addCssClasses("text-muted") }
    }
    if (check.canSignInLaterCount > 0) {
        host.div(signInNotice(check.canSignInLaterCount)) { addCssClasses("alert alert-info") }
    }

    host.actionButton(ActionIcon.DOWNLOAD, tr("Bericht herunterladen"), style = ButtonStyle.OUTLINESECONDARY) {
        onClick {
            downloadCsvFile(
                "import-pruefbericht.csv",
                memberImportReportCsv(
                    rows = check.rows,
                    header = listOf(gettext("Zeile"), gettext("Ergebnis"), gettext("Grund oder Hinweis"), gettext("Feld")),
                    createdLabel = gettext("Wird importiert"),
                    skippedLabel = gettext("Nicht übernommen"),
                    reason = { row -> row.error?.let { memberImportRowErrorText(it) } ?: row.hints.joinToString("; ") { hintText(it) } },
                    field = ::memberImportFieldLabel,
                ),
            )
        }
    }
    // Problems first, so they are visible without paging through thousands of good rows.
    val ordered = check.rows.sortedWith(compareBy({ it.create }, { it.hints.isEmpty() }, { it.recordNumber }))
    if (ordered.size > MEMBER_IMPORT_SHOWN_ROWS) {
        host.div(
            gettext("Angezeigt werden die ersten %1 Zeilen. Der heruntergeladene Bericht enthält alle.", MEMBER_IMPORT_SHOWN_ROWS),
        ) { addCssClasses("text-muted small") }
    }
    host.plainDataTable(
        columns = reportColumns(),
        rows = ordered.take(MEMBER_IMPORT_SHOWN_ROWS),
        label = gettext("Prüfbericht"),
    )

    val applyButton =
        host.actionButton(
            ActionIcon.UPLOAD,
            ngettext("%1 Person importieren", "%1 Personen importieren", check.createCount, check.createCount),
            style = ButtonStyle.PRIMARY,
        )
    if (check.createCount == 0) {
        applyButton.disabled = true
        val reasonId = "lapis-member-import-nothing"
        host.div(tr("Keine Zeile kann importiert werden.")) {
            id = reasonId
            addCssClasses("text-muted small")
        }
        applyButton.setAttribute("aria-describedby", reasonId)
    }
    applyButton.onClick {
        confirmDialog(
            title = gettext("Mitglieder importieren"),
            message =
                ngettext(
                    "%1 Person wird jetzt angelegt.",
                    "%1 Personen werden jetzt angelegt.",
                    check.createCount,
                    check.createCount,
                ),
            confirmLabel = ngettext("%1 Person importieren", "%1 Personen importieren", check.createCount, check.createCount),
            confirmIcon = ActionIcon.UPLOAD,
            confirmStyle = ButtonStyle.PRIMARY,
            extraLines =
                statusBreakdownLines(check.createdByStatus) +
                    listOfNotNull(check.canSignInLaterCount.takeIf { it > 0 }?.let { signInNotice(it) }),
            dangerNote = gettext("Der Import kann nicht rückgängig gemacht werden."),
            focusCancel = true,
        ) { onApply(applyButton) }
    }
}

private fun signInNotice(count: Int): String =
    ngettext(
        "%1 Person kann sich später mit dieser E-Mail-Adresse über die externe Anmeldung verknüpfen, sofern diese eingerichtet ist.",
        "%1 Personen können sich später mit ihrer E-Mail-Adresse über die externe Anmeldung verknüpfen, sofern diese eingerichtet ist.",
        count,
        count,
    )

private fun reportColumns(): List<DataColumn<MemberImportRowResultDto>> =
    listOf(
        textColumn<MemberImportRowResultDto>(title = tr("Zeile"), numeric = true) { it.recordNumber.toString() },
        DataColumn(
            title = tr("Vollständiger Name"),
            primary = true,
            cell = { cell: Container, row -> cell.untrustedDiv(row.displayName) },
        ),
        DataColumn(title = tr("E-Mail"), cell = { cell: Container, row -> cell.untrustedDiv(row.email) }),
        DataColumn(
            title = tr("Ergebnis"),
            cell = { cell: Container, row ->
                if (row.create) {
                    cell.div(tr("Wird importiert")) { addCssClass("text-success") }
                } else {
                    cell.div(tr("Nicht übernommen")) { addCssClasses("text-danger fw-bold") }
                }
            },
        ),
        DataColumn(title = tr("Grund oder Hinweis"), cell = { cell: Container, row -> cell.untrustedDiv(rowNote(row)) }),
    )
