package network.lapis.cloud.client.encounter

import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.Span
import io.kvision.i18n.gettext
import kotlinx.browser.window
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_COLUMNS
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_ROWS
import network.lapis.cloud.shared.domain.EncounterMapCell
import network.lapis.cloud.shared.domain.EncounterMapTemplate

/**
 * V1.9.359 -- the small overview of the grid map in the control bar (opt-in per tab through the switch in the map layer; never stored,
 * hidden below 576 px). A 72 x 48 picture (6 px per tile) inside ONE native button; a tap opens the map layer.
 *
 * - **No name, no initial, no data attribute**: walls and objects are areas, other people are 3 px squares, the viewer is a circle with a
 *   2 px ring (a different SHAPE, never only a colour). The accessible name of the button is the fixed "Karte öffnen"; `aria-describedby`
 *   points at a visually hidden sentence ([description]: row, column, number of people nearby -- the status sentence of the controller),
 *   so that this button is told apart from the dock button of the same name.
 * - **Throttled**: at most one picture per [MIN_PAINT_GAP_MS], through one animation frame ([raf]); the tiles are built once, a paint only
 *   moves the figures. No transition.
 * - It is no icon button (no `title`, no icon): it is built here, not by the icon factory of the bar.
 */
internal class EncounterMiniMap(
    template: EncounterMapTemplate,
    describeId: String,
    onOpen: () -> Unit,
    private val raf: ((Double) -> Unit) -> Unit = { callback -> window.requestAnimationFrame(callback) },
    private val now: () -> Double = { window.performance.now() },
) {
    val button: Button = Button(text = "", style = ButtonStyle.OUTLINESECONDARY, className = "lapis-encounter-minimap")

    /** The hidden sentence the button is described by; the room puts it next to the button. */
    val description: Span = Span(className = "visually-hidden")
    private val grid: Div = Div(className = "lapis-encounter-minimap__grid")
    private val figuresLayer: Div = Div(className = "lapis-encounter-minimap__figures")
    private val figures = LinkedHashMap<String, Span>()
    private var latest: EncounterMapModel? = null
    private var waiting = false
    private var lastPaintAt = Double.NEGATIVE_INFINITY
    private var shownDescription = ""
    private var disposed = false

    /** How many pictures were painted (test aid). */
    var paints: Int = 0
        private set

    init {
        description.setAttribute("id", describeId)
        button.setAttribute("aria-label", gettext("Karte öffnen"))
        button.setAttribute("aria-describedby", describeId)
        for (y in 0 until ENCOUNTER_MAP_ROWS) {
            for (x in 0 until ENCOUNTER_MAP_COLUMNS) {
                val kind =
                    when (template.cell(x, y)) {
                        EncounterMapCell.FLOOR -> "floor"
                        EncounterMapCell.WALL -> "wall"
                        EncounterMapCell.OBJECT -> "object"
                    }
                val tile = Span(className = "lapis-encounter-minimap__tile lapis-encounter-minimap__tile--$kind")
                tile.setAttribute("aria-hidden", "true")
                grid.add(tile)
            }
        }
        figuresLayer.setAttribute("aria-hidden", "true")
        grid.setAttribute("aria-hidden", "true")
        button.add(grid)
        button.add(figuresLayer)
        button.onClick { onOpen() }
    }

    /** Asks for a picture of [model]; many calls in a short time make ONE paint. */
    fun render(model: EncounterMapModel) {
        if (disposed) return
        latest = model
        if (waiting) return
        waiting = true
        raf { frame() }
    }

    fun dispose() {
        disposed = true
        figures.clear()
        button.hide()
        description.hide()
    }

    private fun frame() {
        if (disposed) return
        if (now() - lastPaintAt < MIN_PAINT_GAP_MS) {
            raf { frame() }
            return
        }
        waiting = false
        lastPaintAt = now()
        paint(latest ?: return)
    }

    private fun paint(model: EncounterMapModel) {
        paints++
        val seen = HashSet<String>()
        model.people.forEach { person ->
            seen += person.memberId
            val figure =
                figures.getOrPut(person.memberId) {
                    Span(className = "lapis-encounter-minimap__figure").also { span ->
                        span.setAttribute("aria-hidden", "true")
                        figuresLayer.add(span)
                    }
                }
            figure.setStyle("--x", person.x.toString())
            figure.setStyle("--y", person.y.toString())
            if (person.memberId == model.selfId) figure.addCssClass("is-self") else figure.removeCssClass("is-self")
        }
        figures.keys.filter { it !in seen }.forEach { id -> figures.remove(id)?.let { figuresLayer.remove(it) } }
        // the status is composed by the controller from counts and gettext sentences; it carries no name (those stay in the list "In Ihrer Nähe")
        val status = model.status
        if (status != shownDescription) {
            shownDescription = status
            description.content = status
        }
    }

    private companion object {
        const val MIN_PAINT_GAP_MS = 250.0
    }
}
