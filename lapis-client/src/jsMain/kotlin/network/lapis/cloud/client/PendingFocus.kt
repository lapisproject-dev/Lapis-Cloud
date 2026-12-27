package network.lapis.cloud.client

import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLElement

private const val FOCUS_RESTORE_DELAY_MS = 80

/**
 * V1.9.403 (extracted from the partner server page): the control that gets the focus back after a list was reloaded, so that a screen reader
 * user is not thrown to the top of the page. The control carries `data-control-id`.
 */
internal object PendingFocus {
    var controlId: String? = null

    fun restore() {
        val id = controlId ?: return
        controlId = null
        window.setTimeout({
            (document.querySelector("[data-control-id=\"$id\"]") as? HTMLElement)?.focus()
        }, FOCUS_RESTORE_DELAY_MS)
    }
}
