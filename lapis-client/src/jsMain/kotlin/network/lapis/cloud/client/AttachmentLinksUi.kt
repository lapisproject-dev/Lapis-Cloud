package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.Link
import io.kvision.html.TAG
import io.kvision.html.tag
import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.AttachmentFileView
import network.lapis.cloud.shared.domain.AttachmentRules

/*
 * V1.9.377: the read-side pieces of attachment lists that motions (V1.9.369) and agenda items share. Extracted from MotionAttachmentsUi.kt;
 * the wording (and so the message ids of the catalogs) is unchanged. File names are untrusted text: they only reach the DOM through the
 * `untrusted*` helpers or `sanitizeUntrustedI18nText`, never a toast, a URL or a console.
 */

/** Type label of a download row: the upper-case extension ("PDF"). */
internal fun typeLabel(fileName: String): String = AttachmentRules.extensionOf(fileName).uppercase()

internal fun attachmentDownloadAriaLabel(attachment: AttachmentFileView): String =
    resolvedAttributeText(
        gettext(
            "„%1“ herunterladen, %2, %3",
            sanitizeUntrustedI18nText(attachment.fileName),
            typeLabel(attachment.fileName),
            formatFileSize(attachment.sizeBytes),
        ),
    )

/** One download link: a real link (the server answers `Content-Disposition: attachment`), no `target`, `rel=noopener`, name only via the untrusted helper. */
internal fun Container.attachmentLink(
    attachment: AttachmentFileView,
    url: String,
): Link =
    untrustedLink(label = attachment.fileName, url = url, className = "text-truncate") {
        title = sanitizeUntrustedI18nText(attachment.fileName)
        setAttribute("rel", "noopener")
        setAttribute("aria-label", attachmentDownloadAriaLabel(attachment))
    }

/** The compact variant (conference panel): one line per file, name only (no size, no count, no expansion); nothing without attachments. */
internal fun renderAttachmentLinksCompact(
    card: Container,
    attachments: List<AttachmentFileView>,
    url: (String) -> String,
    className: String,
) {
    if (attachments.isEmpty()) return
    val list = card.tag(TAG.UL, className = "list-unstyled mb-0 $className")
    list.setAttribute("aria-label", resolvedAttributeText(gettext("Anhänge")))
    attachments.forEach { attachment ->
        val item = list.tag(TAG.LI, className = "text-truncate")
        item.attachmentLink(attachment, url(attachment.id))
    }
}
