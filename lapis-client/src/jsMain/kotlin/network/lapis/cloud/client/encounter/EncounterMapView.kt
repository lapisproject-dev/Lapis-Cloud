package network.lapis.cloud.client.encounter

import io.kvision.core.onClick
import io.kvision.core.onEvent
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.Span
import io.kvision.html.TAG
import io.kvision.html.Tag
import io.kvision.html.div
import io.kvision.html.tag
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import kotlinx.browser.document
import kotlinx.browser.window
import network.lapis.cloud.client.ActionIcon
import network.lapis.cloud.client.actionButton
import network.lapis.cloud.client.untrustedContent
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_CLIENT_STEP_MS
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_COLUMNS
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_ROWS
import network.lapis.cloud.shared.domain.EncounterMapCell
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapTemplate
import network.lapis.cloud.shared.domain.tableLetter
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent

/** What the view asks of the room. The room (and its controller) decides; the view never talks to the server. */
internal interface EncounterMapHandler {
    fun step(dir: EncounterMapFacing)

    fun walkTo(index: Int)

    /** V1.9.359: a jump to an anchor or a table (the "Gehe zu ..." list). */
    fun jump(target: EncounterMapJumpTarget)

    fun enterMap()

    fun leaveMap()

    /** The "L" key: speak the own place and the names nearby. */
    fun describeAloud()

    /** V1.9.360: the person chose the graphic or the simple display of the map (a tab-local choice, never stored). */
    fun setRendering(choice: EncounterMapRenderingChoice) {}
}

/** Why the graphic display cannot be chosen right now (the switch then says so in words, never by colour alone). */
internal enum class EncounterMapUnavailableReason {
    /** WebGL is not available, the canvas failed once in this room, or the system asks for forced colours. */
    DEVICE,

    /** The person asked for reduced motion: the picture would glide. */
    MOTION,
}

/** The state of the "Kartendarstellung" switch. */
internal data class EncounterMapToggleState(
    val visible: Boolean,
    /** `true` = the graphic display is on (the button is pressed). */
    val graphic: Boolean,
    val unavailable: EncounterMapUnavailableReason? = null,
)

/** One figure on the board: the element lives as long as the person stays on the map; only its custom properties and classes change. */
private class Figure(
    val root: Div,
    val initials: Span,
    /** V1.9.362: the microphone mark of proximity audio (arcs); crossed out while the microphone is closed. */
    val mic: Span,
) {
    var micShown: Boolean? = null
    var facing: EncounterMapFacing? = null
    var shownInitials: String = ""
    var own: Boolean = false
}

/**
 * V1.9.166 (encounter stage 3, wave 1) -- the grid map as DOM. Built ONCE from the room template (96 tiles, `aria-hidden`); a render only
 * fills it: a figure per person on the map, moved by the CSS custom properties `--x`/`--y` of the figure ITSELF (never a `transform` on an
 * ancestor: the sticky control bar of the room must not get a new containing block).
 *
 * V1.9.167: the view lives in the map overlay ([EncounterMapOverlay], which owns the title, the privacy line and the notice); it builds no heading of its own.
 *
 * - **One tab stop**: the board is a `role="group"` named "Karte" with `tabindex=0`, described by the status line. Arrow keys and W/A/S/D
 *   step (a key with Ctrl, Alt or Meta is left to the browser), "L" speaks the own place and the names nearby, Escape moves the focus to
 *   "Karte verlassen" while the viewer is on the map (a second Escape, or Escape off the map, is left to the overlay around the view: it closes). A click or tap on a tile walks there.
 * - **No name on the board**: a figure shows initials (`aria-hidden`); no `title`, no `aria-label`, no `data-*` carries a name. The names
 *   are only in the list "In Ihrer Nähe", which belongs to the viewer.
 * - **Touch**: below 600 px a small direction pad appears (CSS), buttons of at least 44 px.
 * - Nothing here is stored in the browser.
 *
 * V1.9.360: the view is also the DOM half of the canvas picture ([EncounterCanvasRenderer]): the canvas sits as the first child of the board
 * BEHIND the tiles; while it is on ([setCanvasActive]) the tiles and DOM figures are only made transparent by a CSS class -- they stay, so
 * the keyboard, the click, the screen reader and the status line work exactly as before. A switch "Kartendarstellung" chooses between the two.
 */
internal class EncounterMapView(
    host: Div,
    private val terms: EncounterTerms,
    private val template: EncounterMapTemplate,
    private val handler: EncounterMapHandler,
    private val canWalk: Boolean,
) : EncounterMapRenderer {
    private val section: Div = host.div(className = "lapis-encounter-map")
    private val status: Div = section.div(className = "lapis-encounter-map__status")
    private val display: Div = section.div(className = "lapis-encounter-map__display")
    private val displayButton: Tag =
        display.tag(
            TAG.BUTTON,
            className = "btn btn-outline-secondary btn-sm lapis-encounter-map__display-button",
        )
    private val displayHint: Tag = display.tag(TAG.SPAN, className = "small lapis-encounter-map__display-hint")
    private var toggle = EncounterMapToggleState(visible = false, graphic = true)
    private val board: Div = section.div(className = "lapis-encounter-map__board")
    private val grid: Div = board.div(className = "lapis-encounter-map__grid")
    private val figuresLayer: Div = board.div(className = "lapis-encounter-map__figures")
    private val figures = LinkedHashMap<String, Figure>()

    /** V1.9.362: the ring of the hearing distance around the own figure; `null` while proximity audio is off. */
    private var ring: Div? = null

    /** Whether the viewer stands on the map right now (set by [render]; only a walking viewer ever is). */
    private var selfOnMap = false
    private val actions: Div = section.div(className = "lapis-encounter-map__actions")
    private val enterButton: Button
    private val leaveButton: Button
    private val jumpMenu: EncounterMapJumpMenu
    private val nearHeading: Div = section.div(className = "small fw-semibold lapis-encounter-map__near-heading")
    private val nearList: Tag = section.tag(TAG.UL, className = "small lapis-encounter-map__near")
    private val pad: Div = section.div(className = "lapis-encounter-map__pad")
    private var holdTimer: Int? = null
    private val onHidden: (Event) -> Unit = { if (document.asDynamic().hidden == true) stopHold() }
    private val onBlur: (Event) -> Unit = { stopHold() }

    init {
        status.setAttribute("id", STATUS_ID)
        grid.setAttribute("role", "group")
        grid.setAttribute("aria-label", gettext("Karte"))
        grid.setAttribute("aria-describedby", STATUS_ID)
        grid.setAttribute("tabindex", "0")
        grid.setAttribute("aria-keyshortcuts", "G")
        displayButton.setAttribute("type", "button")
        displayButton.setAttribute("aria-pressed", "true")
        displayHint.setAttribute("id", DISPLAY_HINT_ID)
        displayButton.onClick { onDisplayClick() }
        display.hide()
        buildTiles()
        grid.onEvent { keydown = { event -> onKey(event) } }
        board.onEvent { click = { event -> onBoardClick(event.target) } }
        enterButton = actions.actionButton(ActionIcon.MAP_ENTER, tr("Auf die Karte"), ButtonStyle.OUTLINEPRIMARY, small = true)
        enterButton.onClick { handler.enterMap() }
        leaveButton = actions.actionButton(ActionIcon.MAP_LEAVE, tr("Karte verlassen"), ButtonStyle.OUTLINESECONDARY, small = true)
        leaveButton.onClick { handler.leaveMap() }
        jumpMenu = EncounterMapJumpMenu(host = actions, terms = terms, template = template, onJump = { target -> handler.jump(target) })
        buildPad()
        document.addEventListener("visibilitychange", onHidden)
        window.addEventListener("blur", onBlur)
        if (!canWalk) {
            // An office holder looks only: no entering, no walking, no pad.
            actions.hide()
            pad.hide()
        }
        nearHeading.hide()
        nearList.hide()
        leaveButton.hide()
        jumpMenu.hide()
    }

    /** The board the canvas is inserted into (as its first child, behind the grid). */
    internal val boardElement: HTMLElement? get() = board.getElement() as? HTMLElement

    /** The canvas picture is on or off: the tiles and DOM figures are made transparent by a CSS class (they stay in the tree and in the tab order). */
    fun setCanvasActive(active: Boolean) {
        if (active) section.addCssClass("lapis-encounter-map--graphic") else section.removeCssClass("lapis-encounter-map--graphic")
    }

    /** Shows, hides or disables the "Kartendarstellung" switch. A disabled switch is `aria-disabled` (never the native `disabled`) and says why. */
    fun setRenderingToggle(state: EncounterMapToggleState) {
        toggle = state
        if (!state.visible) {
            display.hide()
            return
        }
        display.show()
        val graphicOn = state.graphic && state.unavailable == null
        displayButton.setAttribute("aria-pressed", graphicOn.toString())
        displayButton.content = if (graphicOn) gettext("Kartendarstellung: Grafisch") else gettext("Kartendarstellung: Einfach")
        val hint =
            when (state.unavailable) {
                null -> null
                EncounterMapUnavailableReason.DEVICE -> gettext("Grafische Karte auf diesem Gerät nicht verfügbar")
                EncounterMapUnavailableReason.MOTION -> gettext("Grafische Karte ist wegen reduzierter Bewegung aus")
            }
        if (hint == null) {
            displayButton.setAttribute("aria-disabled", "false")
            displayButton.removeAttribute("aria-describedby")
            displayHint.content = ""
            displayHint.hide()
        } else {
            displayButton.setAttribute("aria-disabled", "true")
            displayButton.setAttribute("aria-describedby", DISPLAY_HINT_ID)
            displayHint.content = hint
            displayHint.show()
        }
    }

    private fun onDisplayClick() {
        if (!toggle.visible || toggle.unavailable != null) return
        handler.setRendering(if (toggle.graphic) EncounterMapRenderingChoice.SIMPLE else EncounterMapRenderingChoice.GRAPHIC)
    }

    /** Fills the board with [model]. Idempotent; builds nothing but figures. */
    override fun render(model: EncounterMapModel) {
        untrustedContent(status, model.status)
        val seen = HashSet<String>()
        model.people.forEach { person ->
            seen += person.memberId
            val figure = figures.getOrPut(person.memberId) { buildFigure() }
            figure.root.setStyle("--x", person.x.toString())
            figure.root.setStyle("--y", person.y.toString())
            if (figure.facing != person.facing) {
                figure.facing?.let { figure.root.removeCssClass(facingClass(it)) }
                figure.root.addCssClass(facingClass(person.facing))
                figure.facing = person.facing
            }
            val own = person.memberId == model.selfId
            if (figure.own != own) {
                if (own) figure.root.addCssClass("is-self") else figure.root.removeCssClass("is-self")
                figure.own = own
            }
            if (figure.shownInitials != person.initials) {
                untrustedContent(figure.initials, person.initials)
                figure.shownInitials = person.initials
            }
            renderMic(figure, person.memberId, model.proximity)
        }
        renderRing(model)
        figures.keys.filter { it !in seen }.forEach { id -> figures.remove(id)?.let { figuresLayer.remove(it.root) } }
        val walking = model.canWalk
        selfOnMap = walking && model.selfOnMap
        // The button that has the focus is about to leave the picture ("Karte verlassen" is hidden once the person is off the map): hand the focus to the board.
        val focusWasInActions = actions.getElement()?.contains(document.activeElement) == true
        if (walking) {
            jumpMenu.setBusy(model.anchorsBusy)
            if (model.selfOnMap) {
                enterButton.hide()
                leaveButton.show()
                jumpMenu.show()
            } else {
                enterButton.show()
                leaveButton.hide()
                jumpMenu.hide()
            }
            renderJumpNotice(model)
        }
        renderNear(model)
        if (focusWasInActions && !selfOnMap) focusBoard()
    }

    /** V1.9.362: the arcs on a figure whose proximity microphone is open; crossed out (class `is-closed`) while it is closed. Ids only. */
    private fun renderMic(
        figure: Figure,
        memberId: String,
        proximity: EncounterProximityMapView?,
    ) {
        if (proximity == null || !proximity.active) {
            if (figure.micShown != null) figure.mic.hide()
            figure.micShown = null
            return
        }
        val open = memberId in proximity.openMics
        if (figure.micShown == open) return
        figure.mic.show()
        if (open) figure.mic.removeCssClass("is-closed") else figure.mic.addCssClass("is-closed")
        figure.micShown = open
    }

    /** V1.9.362: the ring of 4 tiles around the own figure (the hearing distance); only while the function is on and the viewer stands on the map. */
    private fun renderRing(model: EncounterMapModel) {
        val me = model.people.firstOrNull { it.memberId == model.selfId }
        val active = model.proximity?.active == true && model.selfOnMap && me != null
        if (!active || me == null) {
            ring?.let { figuresLayer.remove(it) }
            ring = null
            return
        }
        val element =
            ring ?: figuresLayer.div(className = "lapis-encounter-map__ring").also {
                it.setAttribute("aria-hidden", "true")
                ring = it
            }
        element.setStyle("--x", me.x.toString())
        element.setStyle("--y", me.y.toString())
    }

    /** The status line under "Gehe zu ...": the one fixed sentence of the last jump (no name, no coordinate). */
    private fun renderJumpNotice(model: EncounterMapModel) {
        val text =
            when (val notice = model.jumpNotice) {
                null -> ""
                is EncounterMapJumpNotice.Arrived -> terms.mapArrived(template = template, target = notice.target)
                EncounterMapJumpNotice.Busy -> terms.mapJumpBusy()
                EncounterMapJumpNotice.NoRoom -> terms.mapJumpNoRoom()
            }
        jumpMenu.showNotice(text = text, seq = model.jumpNoticeSeq, speak = model.jumpNoticeSpeak)
    }

    /** Moves the keyboard focus to the board (used after entering the map). */
    fun focusBoard() {
        (grid.getElement() as? HTMLElement)?.focus()
    }

    /** Moves the focus to "Auf die Karte" when that button is on offer (a walking viewer who is not on the map); `true` if it did. */
    fun focusEnter(): Boolean {
        if (!canWalk || selfOnMap) return false
        val element = enterButton.getElement() as? HTMLElement ?: return false
        element.focus()
        return true
    }

    override fun dispose() {
        stopHold()
        document.removeEventListener("visibilitychange", onHidden)
        window.removeEventListener("blur", onBlur)
        jumpMenu.dispose()
        figures.clear()
        section.hide()
    }

    // ── internals ─────────────────────────────────────────────────────────

    private fun buildTiles() {
        for (y in 0 until ENCOUNTER_MAP_ROWS) {
            for (x in 0 until ENCOUNTER_MAP_COLUMNS) {
                val kind =
                    when (template.cell(x, y)) {
                        EncounterMapCell.FLOOR -> "floor"
                        EncounterMapCell.WALL -> "wall"
                        EncounterMapCell.OBJECT -> "object"
                    }
                val tile = grid.div(className = "lapis-encounter-map__tile lapis-encounter-map__tile--$kind")
                tile.setAttribute("aria-hidden", "true")
                tile.setAttribute("data-cell", (y * ENCOUNTER_MAP_COLUMNS + x).toString())
                // V1.9.359: the letter of a table is a fixed literal (never a name), drawn on its object tile.
                val tableIndex = template.tableLabelTiles.indexOf(y * ENCOUNTER_MAP_COLUMNS + x)
                if (tableIndex >= 0) {
                    val letter = Span(content = tableLetter(tableIndex), className = "lapis-encounter-map__table-letter")
                    letter.setAttribute("aria-hidden", "true")
                    tile.add(letter)
                }
            }
        }
    }

    private fun buildFigure(): Figure {
        val root = figuresLayer.div(className = "lapis-encounter-map__figure")
        root.setAttribute("aria-hidden", "true")
        val initials = Span(className = "lapis-encounter-map__initials")
        root.add(initials)
        val mic = Span(content = ")))", className = "lapis-encounter-map__mic")
        mic.setAttribute("aria-hidden", "true")
        mic.hide()
        root.add(mic)
        return Figure(root = root, initials = initials, mic = mic)
    }

    private fun renderNear(model: EncounterMapModel) {
        nearList.removeAll()
        if (!model.selfOnMap || model.near.isEmpty()) {
            nearHeading.hide()
            nearList.hide()
            return
        }
        nearHeading.content = tr("In Ihrer Nähe")
        nearHeading.show()
        nearList.show()
        model.near.forEach { name ->
            val item = Tag(TAG.LI)
            untrustedContent(item, name)
            nearList.add(item)
        }
        if (model.nearMore > 0) nearList.add(Tag(TAG.LI, content = gettext("und %1 weitere", model.nearMore)))
    }

    private fun buildPad() {
        pad.setAttribute("role", "group")
        pad.setAttribute("aria-label", gettext("Richtungstasten"))
        listOf(
            Pair(EncounterMapFacing.NORTH, Triple(gettext("Nach oben"), "▲", "up")),
            Pair(EncounterMapFacing.WEST, Triple(gettext("Nach links"), "◀", "left")),
            Pair(EncounterMapFacing.EAST, Triple(gettext("Nach rechts"), "▶", "right")),
            Pair(EncounterMapFacing.SOUTH, Triple(gettext("Nach unten"), "▼", "down")),
        ).forEach { (dir, look) ->
            val (label, glyph, area) = look
            val button =
                pad.tag(
                    TAG.BUTTON,
                    className = "btn btn-outline-secondary lapis-encounter-map__pad-button lapis-encounter-map__pad-button--$area",
                )
            button.setAttribute("type", "button")
            button.setAttribute("aria-label", label)
            button.add(Span(content = glyph).also { it.setAttribute("aria-hidden", "true") })
            // A pointer press steps at once and keeps stepping while it is held; the `click` that follows a pointer press is ignored (detail > 0),
            // a keyboard activation (detail = 0) steps exactly once.
            button.onClick { event -> if (event.detail == 0) handler.step(dir) }
            button.onEvent {
                asDynamic().pointerdown = { event: dynamic -> startHold(dir = dir, event = event) }
                asDynamic().pointerup = { _: dynamic -> stopHold() }
                asDynamic().pointercancel = { _: dynamic -> stopHold() }
                asDynamic().lostpointercapture = { _: dynamic -> stopHold() }
            }
        }
    }

    /** A press on a pad button: one step now, then one every pace gap (plus a little, the controller drops presses inside the gap) until released. */
    private fun startHold(
        dir: EncounterMapFacing,
        event: dynamic,
    ) {
        if (!canWalk || event.isPrimary == false || (event.button as? Int ?: 0) != 0) return
        stopHold()
        runCatching { event.target.setPointerCapture(event.pointerId) }
        handler.step(dir)
        holdTimer = window.setInterval({ handler.step(dir) }, ENCOUNTER_MAP_CLIENT_STEP_MS + HOLD_PACE_MARGIN_MS)
    }

    /** Ends a held step (release, cancel, lost capture, hidden tab, lost window focus, the layer closing, dispose). */
    fun stopHold() {
        holdTimer?.let { window.clearInterval(it) }
        holdTimer = null
    }

    private fun onKey(event: KeyboardEvent) {
        if (event.ctrlKey || event.altKey || event.metaKey) return
        val dir =
            when (event.key) {
                "ArrowUp", "w", "W" -> EncounterMapFacing.NORTH
                "ArrowDown", "s", "S" -> EncounterMapFacing.SOUTH
                "ArrowLeft", "a", "A" -> EncounterMapFacing.WEST
                "ArrowRight", "d", "D" -> EncounterMapFacing.EAST
                "g", "G" -> {
                    if (!canWalk || !selfOnMap) return
                    event.preventDefault()
                    jumpMenu.open(focusFirst = true)
                    return
                }
                "l", "L" -> {
                    event.preventDefault()
                    handler.describeAloud()
                    return
                }
                "Escape" -> {
                    // On the map, the first Escape moves to "Karte verlassen" (the overlay stays); in every other case it is left alone, so the
                    // overlay around the view closes. Closing the overlay never leaves the map.
                    val leave = leaveButton.getElement() as? HTMLElement
                    if (selfOnMap && canWalk && leave != null && document.activeElement != leave) {
                        leave.focus()
                        event.preventDefault()
                        event.stopPropagation()
                    }
                    return
                }
                else -> return
            }
        event.preventDefault()
        if (canWalk) handler.step(dir)
    }

    private fun onBoardClick(target: org.w3c.dom.events.EventTarget?) {
        if (!canWalk) return
        val index = (target as? Element)?.closest("[data-cell]")?.getAttribute("data-cell")?.toIntOrNull() ?: return
        handler.walkTo(index)
    }

    private fun facingClass(facing: EncounterMapFacing): String =
        when (facing) {
            EncounterMapFacing.NORTH -> "is-n"
            EncounterMapFacing.EAST -> "is-e"
            EncounterMapFacing.SOUTH -> "is-s"
            EncounterMapFacing.WEST -> "is-w"
        }

    private companion object {
        const val STATUS_ID = "lapis-encounter-map-status"
        const val DISPLAY_HINT_ID = "lapis-encounter-map-display-hint"

        /** The controller drops a step that comes within its pace gap; the timer stays a little behind it so that jitter never swallows one. */
        const val HOLD_PACE_MARGIN_MS = 10
    }
}
