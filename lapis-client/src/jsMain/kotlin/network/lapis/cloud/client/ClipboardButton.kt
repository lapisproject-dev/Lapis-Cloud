package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.i18n.tr
import kotlinx.browser.window

/**
 * Writes [text] to the clipboard and calls [onCopied] only on success (no dishonest "copied" when the clipboard API is missing or refuses).
 */
internal fun copyToClipboard(
    text: String,
    onCopied: () -> Unit,
) {
    val clipboard: dynamic = window.navigator.asDynamic().clipboard
    if (clipboard == null || clipboard == undefined) return
    val promise: dynamic = clipboard.writeText(text)
    promise.then({ onCopied() }, {})
}

/** V1.9.403: a copy button for [value]; the confirmation is announced in [liveRegion] (a mounted `role="status"` element). */
internal fun Container.copyToClipboardButton(
    label: String,
    value: () -> String,
    liveRegion: Div,
): Button {
    val button = newActionButton(ActionIcon.COPY, label, ButtonStyle.OUTLINESECONDARY, small = true)
    button.onClick { copyToClipboard(value()) { liveRegion.content = tr("Kopiert.") } }
    add(button)
    return button
}
