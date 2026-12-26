package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.panel.SimplePanel
import io.kvision.panel.VPanel
import kotlinx.browser.document
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.asList

/**
 * V1.9.397 -- one independently redrawn part of a record page: after a write only the parts that show it are rebuilt, so a form somebody is
 * filling in elsewhere on the page stays. [draw] builds the content from the current data of the page; [redraw] with `manageFocus` puts the
 * focus back: on the opener of the form that was used, else on the same button when it still exists and is enabled, else on the heading.
 */
internal class PageRegion(
    host: Container,
    private val draw: (SimplePanel) -> Unit,
) {
    val panel: SimplePanel = VPanel(spacing = 10).apply { addCssClass("lapis-region") }
    private var lastLabel: String? = null
    private var lastForm: String? = null
    private var listening = false

    init {
        // The hook is registered before the panel is added (addWithLifecycle), and adds the listener once.
        host.addWithLifecycle(panel, onInsert = { vnode -> (vnode.elm as? HTMLElement)?.let { listen(it) } })
        draw(panel)
    }

    private fun listen(element: HTMLElement) {
        if (listening) return
        listening = true
        element.addEventListener(
            "click",
            { event ->
                val button = (event.target as? Element)?.closest("button")
                if (button != null) {
                    lastLabel = accessibleName(button)
                    lastForm = button.closest("[id^='lapis-']")?.id
                }
            },
            true,
        )
    }

    fun redraw(manageFocus: Boolean = false) {
        val active = document.activeElement
        val element = panel.getElement() as? HTMLElement
        // Never pull the focus away from somewhere else on the page; a button that was just disabled leaves it on the body.
        val manage = manageFocus && (active == null || active === document.body || element?.contains(active) == true)
        panel.removeAll()
        draw(panel)
        if (!manage) return
        val label = lastLabel
        val form = lastForm
        whenRendered({ (panel.getElement() as? HTMLElement)?.querySelector("h1, h2") != null }) {
            val root = panel.getElement() as? HTMLElement ?: return@whenRendered
            val opener = form?.let { root.querySelector("[aria-controls='$it']") as? HTMLElement }
            val same =
                label?.let { wanted ->
                    root
                        .querySelectorAll("button:not([disabled])")
                        .asList()
                        .filterIsInstance<HTMLElement>()
                        .firstOrNull { accessibleName(it) == wanted }
                }
            val target = opener ?: same
            if (target != null) {
                target.focus()
            } else {
                val heading = root.querySelector("h2, h1") as? HTMLElement ?: return@whenRendered
                heading.setAttribute("tabindex", "-1")
                heading.focus()
            }
        }
    }

    private fun accessibleName(element: Element): String = (element.getAttribute("aria-label") ?: element.textContent.orEmpty()).trim()
}

/** V1.9.397 -- "put the focus on the title of the next record page" (after "Sitzung anlegen", after a change of the Sitzung's status). */
internal object MeetingPageFocus {
    private var requested = false

    fun request() {
        requested = true
    }

    /** Consumes the request and focuses the page title inside [host] once it is rendered. */
    fun applyTo(host: () -> HTMLElement?) {
        if (!requested) return
        requested = false
        whenRendered({ host()?.querySelector("h1") != null }) {
            val heading = host()?.querySelector("h1") as? HTMLElement ?: return@whenRendered
            heading.setAttribute("tabindex", "-1")
            heading.focus()
        }
    }
}
