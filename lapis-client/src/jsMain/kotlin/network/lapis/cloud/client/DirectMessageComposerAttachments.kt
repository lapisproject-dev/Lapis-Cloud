package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.core.onEvent
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import network.lapis.cloud.shared.domain.AttachmentRules
import org.w3c.dom.HTMLInputElement
import org.w3c.files.File

/*
 * V1.9.233: the attachments of the direct-message composer. Uploads are PENDING on the server until the message is sent; the files are
 * chosen with a hidden multi-file fileInput behind the "Datei anhängen" button. The STATE lives in a [DmComposerAttachments] that the
 * partner list keeps per partner, NOT in the form: a reload of the list rebuilds the form, and a pending upload must survive that (and
 * closing and reopening the conversation). File names are untrusted text: they only reach the DOM through the `untrusted*` helpers or
 * `sanitizeUntrustedI18nText`, never a toast, a URL or a console.
 */

/**
 * The per-partner state of the composer's attachments: the shared [PendingAttachmentList] bound to one conversation partner. UI-free, so
 * it can be driven from a DOM test.
 */
internal class DmComposerAttachments(
    recipientId: String,
    http: DirectMessageAttachmentHttp = DirectMessageHttp,
) : PendingAttachmentList(
        object : PendingAttachmentHttp {
            override suspend fun upload(file: File): MailingUploadOutcome = http.upload(recipientId, file)

            override suspend fun listPending(): List<PendingAttachmentInfo>? =
                http.listPending(recipientId)?.map { PendingAttachmentInfo(id = it.id, fileName = it.fileName, sizeBytes = it.sizeBytes) }

            override suspend fun delete(attachmentId: String): String? = http.delete(attachmentId)
        },
    )

/** The part of the composer that sits in the form: the hidden file input, the list, the hint lines. Returns the "Datei anhängen" button. */
internal class DmComposerAttachmentsView(
    host: Container,
    private val state: DmComposerAttachments,
    /** Called after every state change (the form uses it to enable/disable the send button and to show its hint). */
    private val afterChange: () -> Unit,
) {
    private val list: Tag
    private val fileInput: Tag
    val attachButton: Button

    init {
        fileInput = host.tag(TAG.INPUT, className = "d-none")
        fileInput.setAttribute("type", "file")
        fileInput.setAttribute("multiple", "multiple")
        fileInput.setAttribute("accept", AttachmentRules.acceptAttribute())
        fileInput.setAttribute("tabindex", "-1")
        fileInput.setAttribute("aria-hidden", "true")
        fileInput.onEvent {
            change = {
                val element = fileInput.getElement() as? HTMLInputElement
                val chosen = element?.files?.let { files -> (0 until files.length).mapNotNull { files.item(it) } }.orEmpty()
                // Clear the input so choosing the same file again fires `change` again.
                element?.value = ""
                state.addFiles(chosen)
            }
        }
        attachButton = newActionButton(ActionIcon.ATTACH, tr("Datei anhängen"), ButtonStyle.OUTLINESECONDARY)
        attachButton.onClick { (fileInput.getElement() as? HTMLInputElement)?.click() }
        host.div(
            tr("Bis zu 5 Dateien, je höchstens 10 MB, zusammen höchstens 20 MB."),
            className = "text-muted small",
        )
        host.div(
            tr("Anhänge sieht nur Ihr Gesprächspartner. Lapis prüft Dateien nicht auf Viren."),
            className = "text-muted small",
        )
        list = host.tag(TAG.UL, className = "lapis-dm-composer-attachments list-unstyled mb-0")
        list.setAttribute("aria-live", "polite")
        state.onChange = {
            render()
            afterChange()
        }
        render()
    }

    private fun render() {
        list.removeAll()
        attachButton.disabled = state.sending
        state.drafts.forEach { draft -> renderRow(draft) }
    }

    private fun renderRow(draft: PendingAttachmentDraft) {
        val item = list.tag(TAG.LI, className = "d-flex flex-wrap align-items-center gap-2")
        item.tag(TAG.I, className = fileTypeIcon(draft.mimeType)) { setAttribute("aria-hidden", "true") }
        item.untrustedSpan(draft.fileLabel, className = "text-truncate") { title = sanitizeUntrustedI18nText(draft.fileLabel) }
        item.span(formatFileSize(draft.sizeBytes), className = "text-muted small")
        when (val current = draft.state) {
            PendingDraftState.Uploading ->
                item.span(
                    tr("Wird hochgeladen…"),
                    className = "text-muted small",
                ) { setAttribute("role", "status") }
            is PendingDraftState.Uploaded -> Unit
            is PendingDraftState.Failed ->
                item.span(gettext("Fehlgeschlagen: %1", current.reason), className = "text-danger small") { setAttribute("role", "alert") }
        }
        val remove = item.actionButton(ActionIcon.REMOVE, tr("Entfernen"), ButtonStyle.OUTLINESECONDARY, small = true)
        remove.setAttribute("aria-label", resolvedAttributeText(gettext("„%1“ entfernen", sanitizeUntrustedI18nText(draft.fileLabel))))
        remove.disabled = draft.state is PendingDraftState.Uploading || state.sending
        remove.onClick {
            state.remove(draft)
            attachButton.focus()
        }
    }
}

/** The note below the form while a send must wait; empty when nothing blocks. Pure. */
internal fun dmComposerBlockHint(state: DmComposerAttachments): String? =
    when {
        state.isUploading -> gettext("Bitte warten, bis alle Dateien hochgeladen sind.")
        state.hasFailed -> gettext("Bitte entfernen Sie fehlgeschlagene Dateien.")
        else -> null
    }

/** The hint's host, kept next to the form so the form can show/hide it. */
internal fun Container.dmComposerBlockHintHost(): Div = div(className = "text-muted small") { setAttribute("role", "status") }
