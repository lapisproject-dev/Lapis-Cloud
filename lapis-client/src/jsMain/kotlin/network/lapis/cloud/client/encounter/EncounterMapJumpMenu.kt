package network.lapis.cloud.client.encounter

import io.kvision.core.onClick
import io.kvision.core.onEvent
import io.kvision.html.Div
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.tag
import kotlinx.browser.document
import kotlinx.browser.window
import network.lapis.cloud.shared.domain.EncounterMapAnchor
import network.lapis.cloud.shared.domain.EncounterMapTemplate
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent

/**
 * V1.9.359 -- "Gehe zu ..." of the grid map: one native button that opens a list of jump targets (entrance, podium, centre and, where the
 * template has them, the tables A, B, ...), plus the status line under it that answers every jump.
 *
 * - **Plain buttons**: the opener is a `<button>` with `aria-expanded`/`aria-controls`; each entry is a `<button>` in a `<ul>` (44 px high at
 *   least). ArrowUp/ArrowDown move through the entries (wrapping), Home/End jump to the ends, Enter and Space activate natively. Escape closes
 *   the list ONLY (it is marked as handled, so the layer around stays open) and gives the focus back to the opener; Tab and a click outside
 *   close it as well.
 * - **During a cooldown** the entries carry `aria-disabled` and a dimmed look, NEVER the native `disabled` (it would drop the focus); a click
 *   still reaches the controller, which answers it through the status line.
 * - **The status line** (`role=status`, `aria-live=polite`, `aria-atomic`) is the only announcement of a jump. A repeated identical answer is
 *   announced once per phase and only repainted ([showNotice]); every repeat flashes the line (a border only under reduced motion).
 * - Names of entries are fixed words from [EncounterTerms] plus a letter: never a person. Nothing here is stored.
 */
internal class EncounterMapJumpMenu(
    host: Div,
    private val terms: EncounterTerms,
    private val template: EncounterMapTemplate,
    private val onJump: (EncounterMapJumpTarget) -> Unit,
) {
    private val root: Div = host.div(className = "lapis-encounter-map__jump")
    private val opener: Tag =
        root.tag(
            TAG.BUTTON,
            content = terms.mapJumpButton(),
            className = "btn btn-outline-secondary lapis-encounter-map__jump-open",
        )
    private val list: Tag = root.tag(TAG.UL, className = "lapis-encounter-map__jump-list")
    private val notice: Div = root.div(className = "small lapis-encounter-map__jump-notice")
    private val targets: List<EncounterMapJumpTarget> =
        EncounterMapAnchor.entries.map { EncounterMapJumpTarget.Anchor(it) } +
            template.tableAnchors.indices.map { EncounterMapJumpTarget.Table(it) }
    private val entries = ArrayList<Tag>()
    private var open = false
    private var outsideListener: ((Event) -> Unit)? = null
    private var shownNotice: String = ""
    private var shownSeq = -1
    private var disposed = false

    init {
        opener.setAttribute("type", "button")
        opener.setAttribute("aria-expanded", "false")
        opener.setAttribute("aria-controls", LIST_ID)
        opener.setAttribute("aria-keyshortcuts", "G")
        opener.onClick { if (open) close(returnFocus = true) else open(focusFirst = false) }
        list.setAttribute("id", LIST_ID)
        list.setAttribute("hidden", "")
        targets.forEach { target ->
            val item = Tag(TAG.LI)
            val button =
                item.tag(
                    TAG.BUTTON,
                    content = terms.mapJumpTargetLabel(template = template, target = target),
                    className = "lapis-encounter-map__jump-item",
                )
            button.setAttribute("type", "button")
            button.onClick {
                close(returnFocus = true)
                onJump(target)
            }
            list.add(item)
            entries += button
        }
        list.onEvent { keydown = { event -> onListKey(event) } }
        notice.setAttribute("role", "status")
        notice.setAttribute("aria-live", "polite")
        notice.setAttribute("aria-atomic", "true")
    }

    fun show() {
        root.show()
    }

    fun hide() {
        close(returnFocus = false)
        root.hide()
    }

    val isOpen: Boolean get() = open

    /** Opens the list; [focusFirst] moves the focus to the first entry (the "G" key). */
    fun open(focusFirst: Boolean) {
        if (disposed) return
        if (!open) {
            open = true
            list.removeAttribute("hidden")
            opener.setAttribute("aria-expanded", "true")
            val onOutside: (Event) -> Unit = { event ->
                val inside = root.getElement()?.contains(event.target as? org.w3c.dom.Node) == true
                if (!inside) close(returnFocus = false)
            }
            document.addEventListener("pointerdown", onOutside)
            outsideListener = onOutside
        }
        if (focusFirst) focusEntry(0)
    }

    fun close(returnFocus: Boolean) {
        if (!open) return
        open = false
        list.setAttribute("hidden", "")
        opener.setAttribute("aria-expanded", "false")
        removeOutsideListener()
        if (returnFocus) (opener.getElement() as? HTMLElement)?.focus()
    }

    /** During a jump or its cooldown: `aria-disabled` + dimmed, never `disabled`. */
    fun setBusy(busy: Boolean) {
        entries.forEach {
            if (busy) {
                it.setAttribute("aria-disabled", "true")
                it.addCssClass("is-cooling")
            } else {
                it.removeAttribute("aria-disabled")
                it.removeCssClass("is-cooling")
            }
        }
    }

    /**
     * Shows [text] in the status line. The same text without [speak] leaves the DOM alone (a live region says nothing for an unchanged text);
     * [speak] with the same text clears the line first and sets it again after [REPEAT_GAP_MS] (one DOM patch later), so that it is announced again. [seq] counts the notices.
     */
    fun showNotice(
        text: String,
        seq: Int,
        speak: Boolean,
    ) {
        if (disposed || seq == shownSeq) return
        shownSeq = seq
        if (text == shownNotice) {
            flash()
            if (!speak || text.isEmpty()) return
            notice.content = ""
            // KVision patches the DOM asynchronously: the empty line must reach the real DOM BEFORE the text, otherwise both land in one patch
            // and the live region sees no change at all. Only the latest notice may fill the line again.
            val mine = seq
            window.setTimeout({ if (!disposed && shownSeq == mine) notice.content = text }, REPEAT_GAP_MS)
            return
        }
        shownNotice = text
        notice.content = text
        if (text.isNotEmpty()) flash()
    }

    fun dispose() {
        disposed = true
        removeOutsideListener()
        root.hide()
    }

    // ── internals ─────────────────────────────────────────────────────────

    private fun flash() {
        notice.addCssClass("is-flash")
        window.setTimeout({ if (!disposed) notice.removeCssClass("is-flash") }, FLASH_MS)
    }

    private fun removeOutsideListener() {
        outsideListener?.let { document.removeEventListener("pointerdown", it) }
        outsideListener = null
    }

    /** KVision patches the DOM asynchronously: the entry can take focus only once its list lost the `hidden` attribute in the real DOM. */
    private fun focusEntry(index: Int) {
        var attempts = 0

        fun attempt() {
            if (!open || disposed) return
            val element = entries.getOrNull(index)?.getElement() as? HTMLElement
            val visible = list.getElement()?.hasAttribute("hidden") == false
            if (element != null && visible) {
                element.focus()
            } else if (attempts++ < FOCUS_RETRIES) {
                window.setTimeout({ attempt() }, FOCUS_RETRY_MS)
            }
        }
        attempt()
    }

    private fun onListKey(event: KeyboardEvent) {
        val elements = entries.mapNotNull { it.getElement() as? HTMLElement }
        val current = elements.indexOf(document.activeElement)
        when (event.key) {
            "ArrowDown" -> move(event, elements, if (current < 0) 0 else (current + 1) % elements.size)
            "ArrowUp" -> move(event, elements, if (current <= 0) elements.size - 1 else current - 1)
            "Home" -> move(event, elements, 0)
            "End" -> move(event, elements, elements.size - 1)
            "Escape" -> {
                // Handled here: the layer around must stay open (its document listener skips a prevented event).
                event.preventDefault()
                event.stopPropagation()
                close(returnFocus = true)
            }
            "Tab" -> close(returnFocus = true)
        }
    }

    private fun move(
        event: KeyboardEvent,
        elements: List<HTMLElement>,
        to: Int,
    ) {
        event.preventDefault()
        elements.getOrNull(to)?.focus()
    }

    companion object {
        const val LIST_ID = "lapis-encounter-map-jump-list"
        private const val FLASH_MS = 450
        const val REPEAT_GAP_MS = 60
        private const val FOCUS_RETRIES = 30
        private const val FOCUS_RETRY_MS = 16
    }
}
