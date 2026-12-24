package network.lapis.cloud.client

import io.kvision.form.check.CheckBox
import io.kvision.form.upload.upload
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.BackupOperationLogDto
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.rpc.IBackupService
import org.w3c.files.File

/**
 * Compliance UI wave, screen 2 of 5 -- "Backup & Wiederherstellung", per the approved plan + UI/UX-
 * Design-Team review on `feature/compliance-ui`. See plan "Screen 2 -- BackupScreen.kt" and design
 * decisions D3(b) (restore's irreversibility rigor), the "three distinct restore error paths" table,
 * and the export/operations-log notes.
 *
 * Role gating (verified against `BackupService.kt`/`BackupRoutes.kt`'s `requireRole` call sites,
 * plan "Role-gating per action"): every one of [IBackupService]'s methods AND both raw HTTP routes
 * (`/api/backup/export`, `/api/backup/restore`) require ADMIN, uniformly -- narrower than every
 * other Compliance screen in this wave, and the first ADMIN-only route/nav-entry in this client
 * (see `Routing.kt`/`App.kt`). There is therefore no `canManage`-style split anywhere on this
 * screen: every caller who can even reach `/backup` already has full access to every action on it.
 *
 * The full-organization export/restore bundle bytes never travel over Kilua RPC -- only
 * [IBackupService.listOperations]'s lightweight metadata listing does. The bundle itself moves over
 * the two dedicated HTTP routes ([BackupHttp]), same "large/streamed payload" reasoning
 * `IDocumentService`/[DocumentHttp] already establish.
 */
fun renderBackupScreen(container: SimplePanel) {
    val root =
        container.pageShell(PageWidth.FORM, spacing = 14)
    root.pageHeader(tr("Backup & Wiederherstellung"), intro = PageIntros.forRoute(Routes.BACKUP))

    // ---- Export -------------------------------------------------------------------------------
    root.h2(tr("Export")) { addCssClass("h5") }
    root.div(
        tr(
            "Lädt ein vollständiges ZIP-Backup aller Organisationsdaten herunter. Rein lesend und nicht " +
                "destruktiv; vorab ist die Bestätigung mit Ihrem Passwort nötig.",
        ),
    ) { addCssClasses("text-muted small") }
    val exportStatus = root.div("") { addCssClasses("small mt-1") }
    exportStatus.setAttribute("role", "status")
    val exportButton = newActionButton(ActionIcon.DOWNLOAD, tr("Backup exportieren (.zip)"), ButtonStyle.PRIMARY)
    root.add(exportButton)

    // `confirmed`: the password was already confirmed for this click (keyless instance: the server answered 409 without using the grant up and
    // accepts it for the export without private content), so the second step does not ask again.
    fun runExport(
        withoutPrivateContent: Boolean,
        confirmed: Boolean = false,
    ) {
        val purpose = if (withoutPrivateContent) StepUpPurpose.BACKUP_EXPORT_WITHOUT_PRIVATE else StepUpPurpose.BACKUP_EXPORT
        val start = {
            exportButton.disabled = true
            exportStatus.content = tr("Das Backup wird erstellt ...")
            AppScope.launch {
                val outcome = BackupHttp.export(withoutPrivateContent)
                exportButton.disabled = false
                exportStatus.content = ""
                when (outcome) {
                    ExportOutcome.Downloaded -> notifySuccess(tr("Das Backup wurde heruntergeladen."))
                    ExportOutcome.ContentKeyMissing ->
                        exportWithoutPrivateDialog { runExport(withoutPrivateContent = true, confirmed = true) }
                    is ExportOutcome.Failed ->
                        notifyError(
                            tr("Das Backup konnte nicht erstellt werden. Bitte versuchen Sie es später erneut."),
                        )
                }
            }
            Unit
        }
        if (confirmed) start() else stepUpDialog(purpose) { start() }
    }
    exportButton.onClick { runExport(withoutPrivateContent = false) }

    // ---- Operations log (declared before the restore panel so its `loadOperations`/refresh
    // closure can be passed down as a callback) ------------------------------------------------
    root.h2(tr("Verlauf")) { addCssClass("h5") }
    root.div(
        tr(
            "Protokoll aller bisherigen Export-/Wiederherstellungsversuche -- rein informativ, keine " +
                "Aktionen auf dieser Liste.",
        ),
    ) { addCssClasses("text-muted small") }
    val logPanel = root.vPanel(spacing = 6)

    fun loadOperations() {
        logPanel.removeAll()
        AppScope.launch {
            val operations = guarded { rpcService<IBackupService>().listOperations() } ?: return@launch
            if (operations.isEmpty()) {
                logPanel.p(tr("Noch keine Export-/Wiederherstellungsversuche protokolliert."))
            } else {
                operations.forEach { operation -> renderOperationRow(logPanel, operation) }
            }
        }
    }

    // ---- Restore --------------------------------------------------------------------------------
    root.h2(tr("Wiederherstellung")) { addCssClass("h5") }
    renderRestorePanel(root, onCompleted = ::loadOperations)

    loadOperations()
}

// ================================================================================================
// Restore
// ================================================================================================

/**
 * D3(b): the `allowNonEmptyTarget` checkbox sits ABOVE the upload control, unchecked by default, so
 * the danger framing is read before the file picker even appears. The actual submit button opens
 * [restoreConfirmDialog] rather than restoring directly -- same two-step "trigger, then a bespoke
 * confirm modal" shape [LedgerScreen]'s `postingConfirmDialog` already establishes for its own
 * irreversible action.
 */
private fun renderRestorePanel(
    root: SimplePanel,
    onCompleted: () -> Unit,
) {
    val card = root.vPanel(spacing = 8) { addCssClasses("border rounded p-3") }
    // Formular-Grammatik (V1.4.28): nur die Datei ist Pflicht (die Checkbox ist eine bewusste Zusatzwahl) => gemischt (Fall a):
    // Stern an der Datei und die Legende "* Pflichtfeld"; `aria-required` steht am Upload.
    val form = card.lapisForm()

    val allowNonEmptyTargetField = form.checkField(label = tr("Ziel überschreiben (Zielorganisation enthält bereits Daten)"))
    form.panel.div(
        tr(
            "Ohne diese Option lehnt der Server die Wiederherstellung ab, sobald die Zielorganisation nicht " +
                "leer ist -- das ist der sichere Standardpfad. Aktivieren Sie diese Option nur, wenn Sie " +
                "absichtlich in eine bereits befüllte Organisation wiederherstellen wollen.",
        ),
    ) { addCssClasses("text-muted small") }

    val acknowledgeOmittedField = form.checkField(label = tr("Sicherung ohne private Texte akzeptieren"))
    form.panel.div(
        tr(
            "Eine Sicherung kann ohne die privaten Texte (Direktnachrichten, Gruppenchats, Vorbereitungsnotizen, Anhänge) erstellt " +
                "worden sein. Sie lässt sich nur wiederherstellen, wenn Sie dies bewusst akzeptieren; die Texte fehlen danach.",
        ),
    ) { addCssClasses("text-muted small") }

    val fileUpload = form.panel.upload(label = tr("Backup-Datei (.zip)"))
    val fileField =
        form.register(
            fileUpload,
            label = tr("Backup-Datei (.zip)"),
            required = true,
            requiredMessage = gettext("Bitte eine Datei auswählen."),
        )

    val incompleteWarningPanel = form.panel.vPanel(spacing = 4)
    val successSummaryPanel = form.panel.vPanel(spacing = 4)

    // The "three distinct restore error paths" design decision, plus a success path this design
    // extends (not explicitly specified, but a direct application of the same "never one generic
    // toast" posture): every outcome renders in exactly the block its stakes require, matching
    // D3(b)'s "the RestoreIncompleteException path needs to outlast a page refresh's worth of
    // attention" rationale. Kept as an inline closure (not a top-level function taking `errorBox`
    // as a parameter) so its exact KVision widget type stays compiler-inferred, matching
    // `DocumentsScreen.renderVersionUpload`'s own local-`errorBox` idiom.
    fun handleRestoreOutcome(outcome: RestoreOutcome) {
        when (outcome) {
            is RestoreOutcome.Success -> {
                notifySuccess(tr("Wiederherstellung erfolgreich."))
                val box = successSummaryPanel.vPanel(spacing = 2) { addCssClasses("alert alert-success") }
                box.div(tr("Wiederherstellung erfolgreich abgeschlossen.")) { addCssClass("fw-bold") }
                box.div(
                    gettext(
                        "%1 Tabelle(n), %2 Zeile(n), %3 Datei(en) wiederhergestellt.",
                        outcome.result.tablesRestored,
                        outcome.result.totalRowCount,
                        outcome.result.blobsRestored,
                    ),
                )
                if (outcome.result.warnings.isNotEmpty()) {
                    outcome.result.warnings.forEach { warning ->
                        box.div(gettext("Hinweis: %1", warning)) { addCssClasses("small") }
                    }
                }
            }
            is RestoreOutcome.IncompatibleBundle ->
                form.showFormError(gettext("Diese Datei passt nicht zum erwarteten Sicherungsformat: %1", outcome.message))
            is RestoreOutcome.NonEmptyTarget ->
                form.showFormError(
                    gettext(
                        "Die Zielorganisation enthält bereits Daten. Aktivieren Sie „Ziel überschreiben\", falls " +
                            "das beabsichtigt ist: %1",
                        outcome.message,
                    ),
                )
            is RestoreOutcome.Incomplete -> {
                val box = incompleteWarningPanel.vPanel(spacing = 2) { addCssClasses("alert alert-danger") }
                box.div(
                    gettext(
                        "Die Wiederherstellung wurde nur teilweise durchgeführt -- einzelne Zeilen wurden " +
                            "möglicherweise bereits geschrieben, bevor der Fehler auftrat: %1. Prüfen " +
                            "Sie den Datenbestand und ziehen Sie bei Unsicherheit Ihre Entwicklerin oder Ihren " +
                            "Entwickler hinzu, bevor Sie es erneut versuchen.",
                        outcome.message,
                    ),
                ) { addCssClass("fw-bold") }
            }
            is RestoreOutcome.Other ->
                if (outcome.status == BackupHttp.NETWORK_FAILURE_STATUS) {
                    // Keine Antwort erhalten: der Server kann bereits geschrieben haben -- das sagt die Meldung ehrlich.
                    form.showFormError(
                        gettext(
                            "Die Verbindung wurde unterbrochen, eine Antwort des Servers fehlt: %1. Die Wiederherstellung " +
                                "wurde möglicherweise teilweise ausgeführt -- prüfen Sie den Datenbestand, bevor Sie es erneut versuchen.",
                            outcome.message,
                        ),
                    )
                } else {
                    form.showFormError(gettext("Unerwarteter Fehler (HTTP %1): %2", outcome.status, outcome.message))
                }
        }
    }

    // O1 (Design-Review): Wiederherstellen überschreibt eine Organisation -- eine destruktive Aktion (Richtlinie 2.5). Sie steht
    // deshalb als OUTLINEDANGER in der abgesetzten Zone unter dem Formular; das Formular hat damit KEIN `PRIMARY`.
    val restoreButton = newActionButton(ActionIcon.UNDO, tr("Wiederherstellen"), ButtonStyle.OUTLINEDANGER)
    form.buttons(primary = null, destructive = restoreButton)
    restoreButton.onClick {
        // Erst die Feldprüfung (Datei gewählt?), dann der Bestätigungsdialog -- kein Serveraufruf und keine Sperre des Knopfs
        // hier: die eigentliche Wiederherstellung startet erst NACH dem Dialog (siehe unten).
        if (!form.validateAndReport()) return@onClick
        val selected = fileUpload.value?.firstOrNull()
        val nativeFile = selected?.let { fileUpload.getNativeFile(it) }
        if (nativeFile == null) {
            fileField.showError(gettext("Bitte eine Datei auswählen."))
            return@onClick
        }
        val allowNonEmptyTarget = (allowNonEmptyTargetField.control as CheckBox).value
        val acknowledgeOmitted = (acknowledgeOmittedField.control as CheckBox).value

        restoreConfirmDialog(nativeFile, allowNonEmptyTarget) {
            // V1.9.388: the password confirmation comes AFTER the warning dialog and directly before the upload (valid 120 s, single use).
            stepUpDialog(StepUpPurpose.BACKUP_RESTORE) {
                // The confirm modal itself hides on the first click of "Endgültig wiederherstellen", which leaves this
                // "Wiederherstellen" button clickable again while the upload is still in flight -- disable it for the duration
                // so an impatient double-click cannot fire a second concurrent restore attempt against the same target, same
                // idiom `postingConfirmDialog`'s call site already establishes.
                incompleteWarningPanel.removeAll()
                successSummaryPanel.removeAll()
                // Der Knopf wird erst NACH der sichtbaren Meldung wieder frei ([BackupHttp.restore] wirft bei Netzfehlern nicht, es
                // liefert `RestoreOutcome.Other`); `aria-busy` wie bei jedem Formular-Absenden.
                form.runBusy(restoreButton) {
                    val outcome = BackupHttp.restore(nativeFile, allowNonEmptyTarget, acknowledgeOmitted)
                    handleRestoreOutcome(outcome)
                    onCompleted()
                    // Nur nach Erfolg: bei einem Fehlschlag bleibt die Datei für den nächsten Versuch gewählt. `reset()` statt
                    // `clearInput()` am Feld vorbei: es setzt auch "angefasst/abgesendet" zurück, sonst stünde später ein
                    // Pflichtfehler an einem ungerührten Feld.
                    if (outcome is RestoreOutcome.Success) fileField.reset()
                }
            }
        }
    }
}

/** V1.9.388: the instance holds no content key, so a backup can only be made WITHOUT the private texts -- say so before doing it. */
private fun exportWithoutPrivateDialog(onConfirm: () -> Unit) {
    val modal = Modal(caption = tr("Backup ohne private Texte"))
    modal.div(
        tr(
            "Auf diesem Server ist kein Schlüssel für private Inhalte hinterlegt. Das Backup kann deshalb nur ohne Direktnachrichten, " +
                "Gruppenchats, Vorbereitungsnotizen und Anhänge erstellt werden; diese Texte fehlen dann bei einer Wiederherstellung.",
        ),
    )
    modal.div(tr("Hinterlegen Sie LAPIS_BACKUP_CONTENT_KEY, um sie verschlüsselt mitzusichern.")) { addCssClasses("text-muted small mt-1") }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Ohne private Texte exportieren"), style = ButtonStyle.PRIMARY).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

/**
 * D3(b): bespoke modal, same shape as `LedgerScreen.postingConfirmDialog` and NOT the generic
 * [confirmDialog] (too thin for this stakes level -- a single plain sentence, no file/target
 * preview). Every line of copy below is the design review's exact wording.
 */
private fun restoreConfirmDialog(
    file: File,
    allowNonEmptyTarget: Boolean,
    onConfirm: () -> Unit,
) {
    val modal = Modal(caption = tr("Wiederherstellung bestätigen"))
    modal.div(tr("Diese Wiederherstellung ist NICHT rückgängig zu machen.")) { addCssClasses("fw-bold text-danger") }
    modal.div(
        tr(
            "Sie überschreibt Daten mit dem Stand aus der hochgeladenen Datei. Bereits vorhandene Daten in der " +
                "Zielorganisation können dabei verloren gehen.",
        ),
    )

    val detailRow = modal.hPanel(spacing = 8) { addCssClasses("border rounded p-2 mt-2 mb-2 small") }
    detailRow.div(tr("Datei:")) { addCssClasses("text-muted") }
    detailRow.div(gettext("%1 (%2 Bytes)", file.name, file.size.toLong())) { addCssClass("flex-grow-1") }

    if (allowNonEmptyTarget) {
        modal.div(
            tr(
                "„Ziel überschreiben\" ist aktiviert: diese Organisation hat bereits Daten. Sie werden mit den " +
                    "Daten aus der Datei zusammengeführt/überschrieben.",
            ),
        ) { addCssClasses("fw-bold text-danger mt-1") }
    }

    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(
        Button(tr("Endgültig wiederherstellen"), style = ButtonStyle.DANGER).apply {
            onClick {
                modal.hide()
                onConfirm()
            }
        },
    )
    modal.show()
}

// ================================================================================================
// Operations log -- rein informativ, keine Aktionen auf dieser Liste
// ================================================================================================

private fun renderOperationRow(
    panel: SimplePanel,
    operation: BackupOperationLogDto,
) {
    val row = panel.vPanel(spacing = 4) { addCssClasses("border rounded p-2") }
    val headerRow = row.hPanel(spacing = 8) { addCssClasses("align-items-center") }
    headerRow.typeBadge(backupOperationTypeLabel(operation.operationType), backupOperationTypeColor(operation.operationType))
    headerRow.statusBadge(backupOperationStatusLabel(operation.status), backupOperationStatusColor(operation.status))
    headerRow.div(operation.actorMemberDisplayName ?: gettext("Mitglied %1", operation.actorMemberId)) {
        addCssClasses("flex-grow-1 text-muted small")
    }
    headerRow.div(
        gettext("%1 – %2", formatSystemDateTime(operation.startedAt), formatSystemDateTime(operation.finishedAt)),
    ) { addCssClasses("text-muted small") }

    row.div(
        gettext(
            "%1 Tabelle(n) · %2 Zeile(n) · %3 Datei(en) (%4 Bytes) · Bundle-Größe: %5 Bytes · Format-Version %6",
            operation.tableCount,
            operation.totalRowCount,
            operation.blobCount,
            operation.blobBytesTotal,
            operation.bundleSizeBytes,
            operation.bundleFormatVersion,
        ),
    ) { addCssClasses("small") }

    operation.errorMessage?.let { message ->
        row.div(gettext("Fehler: %1", message)) { addCssClasses("text-danger small") }
    }
}
