package network.lapis.cloud.client

import io.kvision.html.Button

/**
 * V1.9.393 -- marks a "Mehr laden" button as busy while its page loads. `aria-disabled` plus the Bootstrap look, NOT the `disabled`
 * attribute: a disabled button loses the keyboard focus. The click handler has to ignore clicks while busy.
 */
internal fun Button.markLoading(loading: Boolean) {
    if (loading) {
        setAttribute("aria-disabled", "true")
        addCssClass("disabled")
    } else {
        removeAttribute("aria-disabled")
        removeCssClass("disabled")
    }
}
