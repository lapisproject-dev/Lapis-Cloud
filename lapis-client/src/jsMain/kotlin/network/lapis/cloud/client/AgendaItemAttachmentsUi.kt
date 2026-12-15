package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.core.onEvent
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import kotlinx.browser.window
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.AgendaItemDto
import network.lapis.cloud.shared.domain.AttachmentRules
import org.w3c.dom.HTMLInputElement
import org.w3c.files.File

/*
 * V1.9.377: attachments on agenda items ("Am Punkt"): the list sits under the item's title in the agenda table, the "Datei anhängen"
 * button in its action cell. Everybody reads, the recording office writes (the server decides; `canManage` only hides what would be
 * refused), and nothing can be changed once the Sitzung is held or its Protokoll established (`locked`). File names are untrusted text:
 * only the `untrusted*` helpers or `sanitizeUntrustedI18nText` bring them into the DOM, never a toast of their own, a URL or a console.
 */

/** What the write controls of an item need; `null` instead of this = a read-only list. */
internal class AgendaAttachmentManage(
    val http: AgendaAttachmentHttp,
    val locked: Boolean,
    val onChanged: () -> Unit,
)

/**
 * The focus the page should return to after a re-render caused by an attachment change: the "Datei anhängen" button of this item.
 * The agenda is rebuilt after every change, so a removed row's button is gone; the next render consumes this and focuses.
 */
internal object AgendaAttachmentFocus {
    private var itemId: String? = null

    fun request(id: String) {
        itemId = id
    }

    /** `true` exactly once for the requested item. */
    fun consume(id: String): Boolean {
        if (itemId != id) return false
        itemId = null
        return true
    }
}

/**
 * The files of [item] under its title: one row per file (icon, link, "PDF · 1,2 MB"). Nothing for an item without files. With
 * [manage] (the recording office and not [AgendaAttachmentManage.locked]) every row also carries a "Datei entfernen" icon button.
 */
internal fun renderAgendaItemAttachmentList(
    titleCell: Container,
    item: AgendaItemDto,
    manage: AgendaAttachmentManage?,
) {
    if (item.attachments.isEmpty()) return
    val list = titleCell.tag(TAG.UL, className = "list-unstyled mb-0 lapis-agenda-attachments")
    list.setAttribute("aria-label", resolvedAttributeText(gettext("Anhänge zu „%1“", sanitizeUntrustedI18nText(item.title))))
    item.attachments.forEach { attachment ->
        val row = list.tag(TAG.LI, className = "d-flex flex-wrap align-items-center gap-2")
        row.tag(TAG.I, className = fileTypeIcon(attachment.mimeType)) { setAttribute("aria-hidden", "true") }
        row.attachmentLink(attachment, AgendaItemAttachmentHttp.downloadUrl(attachment.id))
        row.span("${typeLabel(attachment.fileName)} · ${formatFileSize(attachment.sizeBytes)}", className = "text-muted small")
        if (manage != null && !manage.locked) {
            val label = sanitizeUntrustedI18nText(gettext("„%1“ von Punkt %2 entfernen", attachment.fileName, item.position))
            val remove = row.tableActionGroup().tableActionButton(ActionIcon.REMOVE, label, ButtonStyle.OUTLINESECONDARY)
            remove.addCssClass("lapis-hit-24")
            remove.onClick {
                confirmDialog(
                    title = tr("Anhang entfernen"),
                    message =
                        sanitizeUntrustedI18nText(
                            gettext("„%1“ entfernen? Alle Mitglieder sehen die Datei danach nicht mehr.", attachment.fileName),
                        ),
                    confirmLabel = tr("Entfernen"),
                    confirmIcon = ActionIcon.DELETE,
                ) {
                    runGuardedAction(remove) {
                        val code = manage.http.delete(attachment.id)
                        if (code == null) {
                            notifySuccess(tr("Anhang entfernt."))
                            AgendaAttachmentFocus.request(item.id)
                            manage.onChanged()
                        } else {
                            notifyError(attachmentRefusalText(code, attachment.fileName, AttachmentContext.AGENDA_ITEM))
                            if (code == "LOCKED") manage.onChanged()
                        }
                    }
                }
            }
        }
    }
}

/**
 * The upload side of one agenda item: a hidden multi-file input behind [attachButton], a pre-check of every chosen file against what the
 * item already holds, then the files go up one after the other. Progress and refusals are lines in [statusHost] (`role=status` /
 * `role=alert`, each refusal closable). After at least one success (or a `LOCKED` answer) the page reloads through [onChanged].
 */
internal class AgendaItemUploadController(
    private val item: AgendaItemDto,
    private val http: AgendaAttachmentHttp,
    private val statusHost: Tag,
    private val attachButton: Button,
    inputHost: Container,
    private val onChanged: () -> Unit,
) {
    private val fileInput: Tag = inputHost.tag(TAG.INPUT, className = "d-none")
    private var busy = false

    init {
        fileInput.setAttribute("type", "file")
        fileInput.setAttribute("multiple", "multiple")
        fileInput.setAttribute("accept", AttachmentRules.acceptAttribute())
        fileInput.setAttribute("tabindex", "-1")
        fileInput.setAttribute("aria-hidden", "true")
        statusHost.setAttribute("aria-live", "polite")
        fileInput.onEvent {
            change = {
                val element = fileInput.getElement() as? HTMLInputElement
                val chosen = element?.files?.let { files -> (0 until files.length).mapNotNull { files.item(it) } }.orEmpty()
                // Clear the input so choosing the same file again fires `change` again.
                element?.value = ""
                addFiles(chosen)
            }
        }
        attachButton.onClick { if (!busy) (fileInput.getElement() as? HTMLInputElement)?.click() }
    }

    fun addFiles(files: List<File>) {
        if (busy || files.isEmpty()) return
        busy = true
        attachButton.disabled = true
        statusHost.removeAll()
        AppScope.launch {
            val existing = item.attachments.map { attachment -> Pair(attachment.fileName, attachment.sizeBytes) }.toMutableList()
            val failures = mutableListOf<String>()
            var uploaded = 0
            var locked = false
            for (file in files) {
                val refusal = attachmentPrecheck(file.name, file.size.toLong(), existing, AttachmentContext.AGENDA_ITEM)
                if (refusal != null) {
                    failures += refusal
                    showFailure(file.name, refusal)
                    continue
                }
                val progress = showProgress(file.name)
                val outcome = http.upload(item.id, file)
                statusHost.remove(progress)
                when (outcome) {
                    is MailingUploadOutcome.Created -> {
                        uploaded++
                        existing += file.name to file.size.toLong()
                    }
                    is MailingUploadOutcome.Refused -> {
                        val text = attachmentRefusalText(outcome.code, file.name, AttachmentContext.AGENDA_ITEM)
                        failures += text
                        showFailure(file.name, text)
                        if (outcome.code == "LOCKED") {
                            locked = true
                            break
                        }
                    }
                }
            }
            busy = false
            attachButton.disabled = false
            if (uploaded > 0) {
                notifySuccess(ngettext("%1 Anhang hinzugefügt.", "%1 Anhänge hinzugefügt.", uploaded, uploaded))
                // The page is rebuilt now and the inline lines go with it: keep the refusals of a mixed batch visible as toasts.
                failures.forEach { notifyError(it) }
            }
            if (uploaded > 0 || locked) onChanged()
        }
    }

    private fun showProgress(fileName: String): Tag {
        val line = statusHost.tag(TAG.DIV, className = "text-muted small")
        line.setAttribute("role", "status")
        line.untrustedSpan(gettext("„%1“ wird hochgeladen…", sanitizeUntrustedI18nText(fileName)))
        return line
    }

    private fun showFailure(
        fileName: String,
        reason: String,
    ) {
        val line = statusHost.tag(TAG.DIV, className = "d-flex align-items-center gap-2 text-danger small")
        line.setAttribute("role", "alert")
        line.untrustedSpan(gettext("„%1“ fehlgeschlagen: %2", sanitizeUntrustedI18nText(fileName), reason))
        val close = line.tableActionButton(ActionIcon.CLOSE, tr("Meldung schließen"), ButtonStyle.OUTLINESECONDARY)
        close.addCssClass("lapis-hit-24")
        close.onClick { statusHost.remove(line) }
    }
}

/** The hint under the agenda table for the recording office: what can be attached, or that the Sitzung is closed for changes. */
internal fun renderAgendaAttachmentHint(
    panel: Container,
    locked: Boolean,
) {
    val text =
        if (locked) {
            tr("Die Sitzung ist abgeschlossen. Anhänge lassen sich nicht mehr ändern.")
        } else {
            tr(
                "Anhänge je Punkt: bis zu 5 Dateien, je höchstens 10 MB, zusammen höchstens 20 MB. " +
                    "Alle Mitglieder sehen sie. Lapis prüft Dateien nicht auf Viren.",
            )
        }
    panel.div(text, className = "text-muted small mt-1 lapis-agenda-attachment-hint")
}

/** Focuses [button] after the next render patch when the page was rebuilt because of an attachment change on [itemId]. */
internal fun restoreAgendaAttachmentFocus(
    itemId: String,
    button: Button,
) {
    if (AgendaAttachmentFocus.consume(itemId)) {
        window.setTimeout({ button.focus() }, FOCUS_AFTER_PATCH_DELAY_MS)
    }
}
