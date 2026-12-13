package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.core.onEvent
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Link
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.span
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.table.HeaderCell
import io.kvision.table.Scope
import io.kvision.table.cell
import io.kvision.table.row
import network.lapis.cloud.shared.domain.AttachmentRules
import network.lapis.cloud.shared.domain.MotionAttachmentDto
import network.lapis.cloud.shared.domain.MotionDto
import network.lapis.cloud.shared.domain.MotionInput
import network.lapis.cloud.shared.rpc.IGovernanceService
import org.w3c.dom.HTMLInputElement

/*
 * V1.9.369: attachments on motions. Form side: an upload list (state in [PendingAttachmentList], pending on the server until the motion
 * is submitted). Read side: the attachment links of a motion page and of the conference panel. File names are untrusted text: they only
 * reach the DOM through the `untrusted*` helpers or `sanitizeUntrustedI18nText`, never a toast, a URL or a console.
 */

/** The two ways to submit a motion -- an interface so a DOM test can see which one the form takes. */
internal interface MotionSubmitter {
    suspend fun submitMotion(input: MotionInput): MotionDto?

    suspend fun submitMotionWithAttachments(
        input: MotionInput,
        attachmentIds: List<String>,
    ): MotionDto?
}

/**
 * The real submitter. A motion with attachments is an own RPC method; [guarded] vs [electionGuarded] decides how a refusal is shown:
 * for a submit with attachments a conflict is (almost always) the uniform "attachments could not be taken over" refusal, for an
 * amendment without them it is the running-decision conflict of V1.9.54.
 */
internal object RpcMotionSubmitter : MotionSubmitter {
    override suspend fun submitMotion(input: MotionInput): MotionDto? =
        if (input.amendsMotionId != null) {
            electionGuarded(
                conflictMessage =
                    tr(
                        "Zu diesem Antrag läuft gerade eine Wahl, eine Abstimmung oder ein Konsensieren. " +
                            "Änderungsanträge sind erst danach wieder möglich.",
                    ),
            ) { rpcService<IGovernanceService>().submitMotion(input) }
        } else {
            guarded { rpcService<IGovernanceService>().submitMotion(input) }
        }

    override suspend fun submitMotionWithAttachments(
        input: MotionInput,
        attachmentIds: List<String>,
    ): MotionDto? =
        electionGuarded(
            conflictMessage =
                if (input.amendsMotionId != null) {
                    // A conflict of an amendment may also be the running decision of V1.9.54; the files stay pending then.
                    tr(
                        "Der Antrag konnte nicht eingereicht werden. Zu dem geänderten Antrag läuft möglicherweise gerade eine Wahl, " +
                            "eine Abstimmung oder ein Konsensieren (Änderungsanträge sind erst danach wieder möglich), oder die Anhänge " +
                            "konnten nicht übernommen werden. Ihre hochgeladenen Dateien bleiben in der Liste erhalten.",
                    )
                } else {
                    tr("Die Anhänge konnten nicht übernommen werden. Bitte laden Sie sie erneut hoch.")
                },
        ) { rpcService<IGovernanceService>().submitMotionWithAttachments(input, attachmentIds) }
}

/** The note below the submit button while it must wait; `null` when nothing blocks. Pure. */
internal fun motionAttachmentBlockHint(state: PendingAttachmentList): String? =
    if (state.blocksSend) {
        gettext(
            "Bitte warten Sie, bis alle Anhänge hochgeladen sind, oder entfernen Sie fehlgeschlagene Dateien.",
        )
    } else {
        null
    }

/**
 * The "Anhänge" section of the motion form: hidden file input, button, the three notes, then the upload table (variant
 * [AttachmentPickerVariant.TABLE]). [afterChange] runs after every state change (the form uses it to block the submit button).
 */
internal class MotionAttachmentsFormSection(
    host: Container,
    private val state: PendingAttachmentList,
    private val afterChange: () -> Unit,
) {
    private val fileInput: Tag
    private val listHost: Tag
    val attachButton: Button

    init {
        host.h2(tr("Anhänge"), className = "h6 mb-0")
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
        host.add(attachButton)
        host.div(tr("Bis zu 5 Dateien, je höchstens 10 MB, zusammen höchstens 20 MB."), className = "text-muted small")
        host.div(
            tr("Anhänge sehen alle Mitglieder, wie den Antragstext. Lapis prüft Dateien nicht auf Viren."),
            className = "text-muted small",
        )
        host.div(tr("Nach dem Einreichen lassen sich Anhänge nicht mehr ändern oder entfernen."), className = "text-muted small")
        listHost = host.tag(TAG.DIV, className = "lapis-motion-form-attachments")
        listHost.setAttribute("aria-live", "polite")
        state.onChange = {
            render()
            afterChange()
        }
        render()
    }

    private fun render() {
        listHost.removeAll()
        attachButton.disabled = state.sending
        val drafts = state.drafts
        if (drafts.isEmpty()) return
        val table = listHost.standardTable(emptyList())
        table.addHeaderCell(plainHeaderCell(TableHeader(tr("Datei"))))
        table.addHeaderCell(plainHeaderCell(TableHeader(tr("Größe"), numeric = true)))
        table.addHeaderCell(plainHeaderCell(TableHeader(tr("Status"))))
        table.addHeaderCell(HeaderCell(content = tr("Aktionen"), scope = Scope.COL) { addCssClass("visually-hidden") })
        drafts.forEach { draft ->
            table.row {
                cell {
                    tag(TAG.I, className = fileTypeIcon(draft.mimeType) + " me-1") { setAttribute("aria-hidden", "true") }
                    untrustedSpan(draft.fileLabel, className = "text-truncate") { title = sanitizeUntrustedI18nText(draft.fileLabel) }
                }
                numCell { cellText(formatFileSize(draft.sizeBytes)) }
                cell {
                    when (val current = draft.state) {
                        PendingDraftState.Uploading ->
                            span(tr("Wird hochgeladen…"), className = "text-muted small") { setAttribute("role", "status") }
                        is PendingDraftState.Uploaded -> span(tr("Hochgeladen"), className = "text-muted small")
                        is PendingDraftState.Failed ->
                            span(gettext("Fehlgeschlagen: %1", current.reason), className = "text-danger small") {
                                setAttribute("role", "alert")
                            }
                    }
                }
                cell {
                    // Only a PENDING row can be removed: a submitted attachment is immutable (the form never lists those).
                    val remove =
                        tableActionGroup().actionButton(
                            ActionIcon.REMOVE,
                            tr("Entfernen"),
                            ButtonStyle.OUTLINESECONDARY,
                            small = true,
                        )
                    remove.setAttribute(
                        "aria-label",
                        resolvedAttributeText(gettext("„%1“ entfernen", sanitizeUntrustedI18nText(draft.fileLabel))),
                    )
                    remove.disabled = draft.state is PendingDraftState.Uploading || state.sending
                    remove.onClick {
                        state.remove(draft)
                        attachButton.focus()
                    }
                }
            }
        }
    }
}

/** Deletes every pending upload of the list on the server (form cancelled): the rows leave the list at once, failures are silent (the cleaner gets them). */
internal fun discardPendingAttachments(state: PendingAttachmentList) {
    state.drafts.forEach { draft -> if (draft.state is PendingDraftState.Uploaded) state.remove(draft) }
}

/** Type label of a download row: the upper-case extension ("PDF"). */
private fun typeLabel(fileName: String): String = AttachmentRules.extensionOf(fileName).uppercase()

private fun downloadAriaLabel(attachment: MotionAttachmentDto): String =
    resolvedAttributeText(
        gettext(
            "„%1“ herunterladen, %2, %3",
            sanitizeUntrustedI18nText(attachment.fileName),
            typeLabel(attachment.fileName),
            formatFileSize(attachment.sizeBytes),
        ),
    )

/** One download link: a real link (the server answers `Content-Disposition: attachment`), no `target`, `rel=noopener`, name only via the untrusted helper. */
private fun Container.attachmentLink(attachment: MotionAttachmentDto): Link {
    val link =
        untrustedLink(label = attachment.fileName, url = MotionAttachmentHttp.downloadUrl(attachment.id), className = "text-truncate") {
            title = sanitizeUntrustedI18nText(attachment.fileName)
            setAttribute("rel", "noopener")
            setAttribute("aria-label", downloadAriaLabel(attachment))
        }
    return link
}

/**
 * The attachments of a motion page: heading "Anhänge", then the list in the server's order, each row icon, link and "PDF · 1,2 MB".
 * Nothing at all for a motion without attachments. No edit controls: submitted attachments are immutable.
 */
internal fun renderMotionAttachmentList(
    panel: Container,
    motion: MotionDto,
) {
    if (motion.attachments.isEmpty()) return
    panel.h2(tr("Anhänge"), className = "h6 mb-0")
    val list = panel.tag(TAG.UL, className = "list-unstyled mb-0 lapis-motion-attachments")
    list.setAttribute("aria-label", resolvedAttributeText(gettext("Anhänge")))
    motion.attachments.forEach { attachment ->
        val item = list.tag(TAG.LI, className = "d-flex flex-wrap align-items-center gap-2")
        item.tag(TAG.I, className = fileTypeIcon(attachment.mimeType)) { setAttribute("aria-hidden", "true") }
        item.attachmentLink(attachment)
        item.span("${typeLabel(attachment.fileName)} · ${formatFileSize(attachment.sizeBytes)}", className = "text-muted small")
    }
}

/** The compact variant of the conference panel: one line per file, name only (no size, no count, no expansion); nothing without attachments. */
internal fun renderMotionAttachmentLinksCompact(
    card: Container,
    attachments: List<MotionAttachmentDto>,
) {
    if (attachments.isEmpty()) return
    val list = card.tag(TAG.UL, className = "list-unstyled mb-0 conference-meeting-motion-attachments")
    list.setAttribute("aria-label", resolvedAttributeText(gettext("Anhänge")))
    attachments.forEach { attachment ->
        val item = list.tag(TAG.LI, className = "text-truncate")
        item.attachmentLink(attachment)
    }
}
