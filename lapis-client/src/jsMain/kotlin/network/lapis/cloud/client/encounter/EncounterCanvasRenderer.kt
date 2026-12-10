package network.lapis.cloud.client.encounter

import kotlinx.browser.document
import kotlinx.browser.window
import network.lapis.cloud.client.maplibre.ResizeObserver
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_COLUMNS
import network.lapis.cloud.shared.domain.ENCOUNTER_MAP_ROWS
import network.lapis.cloud.shared.domain.EncounterMapCell
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapTemplate
import network.lapis.cloud.shared.domain.tableLetter
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.MutationObserver
import org.w3c.dom.MutationObserverInit
import org.w3c.dom.events.Event
import kotlin.math.max
import kotlin.math.min

/** The seven colours of the picture, read from the `--lapis-encounter-*` tokens of the page (so the canvas matches the DOM board, also in the dark theme). */
internal data class EncounterCanvasColors(
    val floor: Int,
    val grid: Int,
    val wall: Int,
    val table: Int,
    val figureFill: Int,
    val figureStroke: Int,
    val text: Int,
)

/** The browser seams of [EncounterCanvasRenderer]: the clock, the frame timer, the page state. A test replaces all of them by hand-driven fakes. */
internal class EncounterCanvasPlatform(
    val clock: () -> Double = { window.performance.now() },
    val raf: (callback: (Double) -> Unit) -> Int = { callback -> window.requestAnimationFrame(callback) },
    val cancelRaf: (Int) -> Unit = { id -> window.cancelAnimationFrame(id) },
    val isHidden: () -> Boolean = { document.asDynamic().hidden == true },
    val reducedMotion: () -> Boolean = { window.matchMedia("(prefers-reduced-motion: reduce)").matches },
    /** Runs [action] once after the given milliseconds; returns what cancels it. */
    val after: (ms: Int, action: () -> Unit) -> (() -> Unit) = { ms, action ->
        val id = window.setTimeout({ action() }, ms)
        ({ window.clearTimeout(id) })
    },
    val colors: () -> EncounterCanvasColors = ::readEncounterCanvasColors,
    val devicePixelRatio: () -> Double = { window.devicePixelRatio },
)

/** `#rgb`, `#rrggbb` or `rgb(r, g, b)` to `0xRRGGBB`; `null` for anything else. */
internal fun parseCssColor(value: String): Int? {
    val v = value.trim()
    if (v.startsWith("#")) {
        val hex = v.substring(1)
        val full =
            when (hex.length) {
                3 -> hex.map { "$it$it" }.joinToString("")
                6 -> hex
                else -> return null
            }
        return full.toIntOrNull(16)
    }
    val match = Regex("""^rgba?\(\s*(\d{1,3})[\s,]+(\d{1,3})[\s,]+(\d{1,3})""").find(v) ?: return null
    val (r, g, b) = match.destructured
    val channels = listOf(r.toInt(), g.toInt(), b.toInt())
    if (channels.any { it > 255 }) return null
    return (channels[0] shl 16) or (channels[1] shl 8) or channels[2]
}

// Only a net for a page without theme.css (never in the app): the light-theme values of the tokens in theme.css (`--lapis-encounter-*`).
// Colour literals by exception: each line is pinned in the R9 ledger of ClientUiGuidelineTripwireTest, keep both in step with theme.css.
private const val FALLBACK_SCENE_INK = 0xB9AB8E
private const val FALLBACK_SCENE_TINT = 0xF1EBDD
private const val FALLBACK_SEAT = 0xE3D9C6
private const val FALLBACK_SEAT_TEXT = 0x3B3121

internal fun readEncounterCanvasColors(): EncounterCanvasColors {
    val style = window.getComputedStyle(document.documentElement as HTMLElement)

    fun token(
        name: String,
        fallback: Int,
    ): Int = parseCssColor(style.getPropertyValue(name)) ?: fallback
    val ink = token("--lapis-encounter-scene-ink", FALLBACK_SCENE_INK)
    val seat = token("--lapis-encounter-seat", FALLBACK_SEAT)
    val seatText = token("--lapis-encounter-seat-text", FALLBACK_SEAT_TEXT)
    return EncounterCanvasColors(
        floor = token("--lapis-encounter-scene-tint", FALLBACK_SCENE_TINT),
        grid = ink,
        wall = ink,
        table = seat,
        figureFill = seat,
        figureStroke = seatText,
        text = seatText,
    )
}

/** One person on the canvas: the two nodes and the motion state. Coordinates are tiles. */
private class CanvasFigure(
    val shape: EncounterPixiGraphics,
) {
    /** Made (again) whenever the tile size or the colours change, so that the text follows the size of the figure. */
    var label: EncounterPixiLabel? = null
    var fromX = 0.0
    var fromY = 0.0
    var toX = 0.0
    var toY = 0.0
    var startMs = 0.0
    var jump = false
    var facing: EncounterMapFacing? = null
    var own = false
    var shownInitials = ""
    var shapeTile = 0.0
    var shapeOwn = false
    var shapeFacing: EncounterMapFacing? = null
    var placed = false

    fun settledAt(now: Double): Boolean = EncounterMotion.isSettled(startMs, now, jump)
}

/**
 * V1.9.360 (encounter stage 3, wave 3) -- the canvas picture of the grid map, drawn with Pixi.js (WebGL) BEHIND the transparent DOM board.
 *
 * - **A picture, never a control.** The canvas is `aria-hidden`, `pointer-events: none`, carries no `role`, `title`, `aria-label` or `data-*`,
 *   and Pixi's event and accessibility systems are switched off. Keyboard, click, screen reader and the status line stay with [EncounterMapView]
 *   (its tiles are only made transparent by a CSS class). So the canvas needs no second input path and cannot leak a name: it draws the same
 *   two initials the DOM figure shows.
 * - **Loads once, fails quietly once.** [start] loads the chunk and makes the renderer; on any failure (load, 8 s timeout, init, lost context,
 *   an exception while drawing) the renderer frees itself, calls [onFailed] ONCE and never tries again. Nothing is logged, nothing is stored.
 * - **Frames only when something moves.** No ticker: a frame is requested when the model changed, the size changed, the theme changed, or a figure
 *   is still gliding; a hidden tab or a closed layer draws nothing. A person who asked for reduced motion gets no gliding.
 */
internal class EncounterCanvasRenderer(
    private val host: HTMLElement,
    private val template: EncounterMapTemplate,
    private val loader: EncounterPixiLoader,
    private val platform: EncounterCanvasPlatform = EncounterCanvasPlatform(),
    /** The canvas is in the page and has drawn its first picture: the room hides the DOM figures and fades the canvas in. */
    private val onReady: () -> Unit,
    /** The canvas gave up (once): the room goes back to the DOM board. */
    private val onFailed: () -> Unit,
    private val loadTimeoutMs: Int = LOAD_TIMEOUT_MS,
) : EncounterMapRenderer {
    private var scene: EncounterPixiScene? = null
    private var canvasElement: HTMLCanvasElement? = null
    private var started = false
    private var ready = false
    private var disposed = false
    private var cancelTimeout: (() -> Unit)? = null
    private var pendingModel: EncounterMapModel? = null
    private var colors: EncounterCanvasColors = platform.colors()
    private var staticLayer: EncounterPixiGraphics? = null
    private val tableLabels = ArrayList<EncounterPixiLabel>()
    private val figures = LinkedHashMap<String, CanvasFigure>()
    private var tile = 0.0
    private var widthPx = 0.0
    private var heightPx = 0.0
    private var rafId: Int? = null
    private var staticDirty = true
    private var resizeObserver: ResizeObserver? = null
    private var themeObserver: MutationObserver? = null
    private var themeQuery: dynamic = null
    private var drawCount = 0
    private var shown = false

    private val onVisibility: (Event) -> Unit = { if (!platform.isHidden()) requestFrame() }
    private val onContextLost: (Event) -> Unit = { fail() }
    private val onThemeChange: (Event) -> Unit = { themeChanged() }

    internal val isReadyForTest: Boolean get() = ready
    internal val drawCountForTest: Int get() = drawCount
    internal val isFailedForTest: Boolean get() = failed
    private var failed = false

    /** Loads Pixi and builds the renderer. Idempotent: a second call (or a call after a failure) does nothing. */
    fun start() {
        if (started || disposed) return
        started = true
        cancelTimeout = platform.after(loadTimeoutMs) { fail() }
        try {
            loader.load().then({ loaded -> onLoaded(loaded) }, { _ -> fail() })
        } catch (_: Throwable) {
            fail()
        }
    }

    override fun render(model: EncounterMapModel) {
        pendingModel = model
        if (!ready || disposed) return
        try {
            applyModel(model)
        } catch (_: Throwable) {
            fail()
        }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        cancelTimeout?.invoke()
        cancelTimeout = null
        rafId?.let { platform.cancelRaf(it) }
        rafId = null
        document.removeEventListener("visibilitychange", onVisibility)
        resizeObserver?.disconnect()
        resizeObserver = null
        themeObserver?.disconnect()
        themeObserver = null
        themeQuery?.removeEventListener("change", onThemeChange)
        themeQuery = null
        canvasElement?.removeEventListener("webglcontextlost", onContextLost)
        figures.clear()
        tableLabels.clear()
        staticLayer = null
        val current = scene
        scene = null
        current?.let { runCatching { it.destroy() } }
        canvasElement?.let { c -> c.parentNode?.removeChild(c) }
        canvasElement = null
        ready = false
    }

    // ── internals ─────────────────────────────────────────────────────────

    private fun fail() {
        if (disposed) return
        failed = true
        dispose()
        onFailed()
    }

    private fun onLoaded(loaded: EncounterPixiScene) {
        if (disposed) {
            runCatching { loaded.destroy() }
            return
        }
        scene = loaded
        val size = max(host.clientWidth, MIN_INIT_WIDTH_PX).toDouble()
        val init =
            EncounterPixiInit(
                widthPx = size,
                heightPx = size * ENCOUNTER_MAP_ROWS / ENCOUNTER_MAP_COLUMNS,
                resolution = min(max(platform.devicePixelRatio(), 1.0), MAX_RESOLUTION),
            )
        try {
            loaded.init(init).then({ onInitialised() }, { _ -> fail() })
        } catch (_: Throwable) {
            fail()
        }
    }

    private fun onInitialised() {
        val current = scene
        if (disposed || current == null) return
        try {
            val canvas = current.canvas
            canvas.className = "lapis-encounter-map__canvas"
            canvas.setAttribute("aria-hidden", "true")
            canvas.style.setProperty("pointer-events", "none")
            canvas.addEventListener("webglcontextlost", onContextLost)
            canvasElement = canvas
            // the floor layer is the first node of the stage, so every figure stands above it
            staticLayer = current.newGraphics()
            host.insertBefore(canvas, host.firstChild)
            document.addEventListener("visibilitychange", onVisibility)
            observeHost()
            observeTheme()
            cancelTimeout?.invoke()
            cancelTimeout = null
            ready = true
            fitToHost()
            pendingModel?.let { applyModel(it) }
            requestFrame()
        } catch (_: Throwable) {
            fail()
        }
    }

    private fun observeHost() {
        val observer =
            ResizeObserver { _, _ ->
                try {
                    if (!disposed && ready) {
                        fitToHost()
                        pendingModel?.let { applyModel(it) }
                    }
                } catch (_: Throwable) {
                    fail()
                }
            }
        observer.observe(host)
        resizeObserver = observer
    }

    private fun observeTheme() {
        val observer = MutationObserver { _, _ -> themeChanged() }
        observer.observe(
            document.documentElement as HTMLElement,
            MutationObserverInit(attributes = true, attributeFilter = arrayOf("data-theme", "class")),
        )
        themeObserver = observer
        val query = window.matchMedia("(prefers-color-scheme: dark)").asDynamic()
        query.addEventListener("change", onThemeChange)
        themeQuery = query
    }

    private fun themeChanged() {
        if (disposed || !ready) return
        val next = platform.colors()
        if (next == colors) return
        colors = next
        staticDirty = true
        figures.values.forEach { it.shapeTile = 0.0 }
        requestFrame()
    }

    /** Reads the size of the board; the picture is rebuilt when it changed. A board of width 0 (the layer is closed) draws nothing. */
    private fun fitToHost() {
        val w = host.clientWidth.toDouble()
        if (w <= 0.0) {
            tile = 0.0
            return
        }
        val h = w * ENCOUNTER_MAP_ROWS / ENCOUNTER_MAP_COLUMNS
        if (w != widthPx || h != heightPx) {
            widthPx = w
            heightPx = h
            tile = w / ENCOUNTER_MAP_COLUMNS
            scene?.resize(w, h)
            staticDirty = true
            figures.values.forEach { it.shapeTile = 0.0 }
        } else {
            tile = w / ENCOUNTER_MAP_COLUMNS
        }
    }

    private fun applyModel(model: EncounterMapModel) {
        val s = scene ?: return
        val now = platform.clock()
        val calm = platform.reducedMotion()
        val seen = HashSet<String>()
        model.people.take(MAX_FIGURES).forEach { person ->
            seen += person.memberId
            val figure =
                figures.getOrPut(person.memberId) {
                    CanvasFigure(shape = s.newGraphics())
                }
            val newX = person.x.toDouble()
            val newY = person.y.toDouble()
            if (!figure.placed) {
                figure.fromX = newX
                figure.fromY = newY
                figure.toX = newX
                figure.toY = newY
                figure.startMs = now - EncounterMotion.STEP_MS
                figure.jump = false
                figure.placed = true
            } else if (newX != figure.toX || newY != figure.toY) {
                // the glide starts where the figure is drawn right now
                val here = currentPosition(figure, now)
                val jump = EncounterMotion.isJump(figure.toX.toInt(), figure.toY.toInt(), person.x, person.y)
                figure.fromX = here.x
                figure.fromY = here.y
                figure.toX = newX
                figure.toY = newY
                figure.startMs = if (calm) now - EncounterMotion.STEP_MS else now
                figure.jump = jump && !calm
            }
            figure.facing = person.facing
            figure.own = person.memberId == model.selfId
            if (figure.shownInitials != person.initials) {
                figure.shownInitials = person.initials
                figure.label?.text = person.initials
            }
        }
        figures.keys.filter { it !in seen }.forEach { id ->
            figures.remove(id)?.let { gone ->
                gone.shape.destroy()
                gone.label?.destroy()
            }
        }
        requestFrame()
    }

    private fun currentPosition(
        figure: CanvasFigure,
        now: Double,
    ): EncounterMotionPoint =
        if (figure.jump) {
            EncounterMotionPoint(figure.toX, figure.toY)
        } else {
            EncounterMotion.positionAt(
                EncounterMotionPoint(figure.fromX, figure.fromY),
                EncounterMotionPoint(figure.toX, figure.toY),
                figure.startMs,
                now,
            )
        }

    private fun requestFrame() {
        if (disposed || !ready || rafId != null) return
        rafId = platform.raf { _ -> frame() }
    }

    private fun frame() {
        rafId = null
        if (disposed || !ready) return
        try {
            if (platform.isHidden()) return // the visibilitychange handler asks again
            fitToHost()
            if (tile <= 0.0) return // the layer is closed; the size observer asks again when it opens
            val s = scene ?: return
            if (staticDirty) rebuildStatic(s)
            val now = platform.clock()
            var moving = false
            figures.values.forEach { figure ->
                updateShape(s, figure)
                val pos = currentPosition(figure, now)
                val cx = (pos.x + 0.5) * tile
                val cy = (pos.y + 0.5) * tile
                figure.shape.x = cx
                figure.shape.y = cy
                figure.label?.x = cx
                figure.label?.y = cy
                val alpha = if (figure.jump) EncounterMotion.fadeAlphaAt(figure.startMs, now) else 1.0
                figure.shape.alpha = alpha
                figure.label?.alpha = alpha
                if (!figure.settledAt(now)) moving = true
            }
            s.render()
            drawCount++
            if (!shown) {
                shown = true
                onReady()
            }
            if (moving) requestFrame()
        } catch (_: Throwable) {
            fail()
        }
    }

    private fun rebuildStatic(s: EncounterPixiScene) {
        val layer = staticLayer ?: s.newGraphics().also { staticLayer = it }
        layer.clear()
        layer.fillRect(0.0, 0.0, widthPx, heightPx, colors.floor)
        for (y in 0 until ENCOUNTER_MAP_ROWS) {
            for (x in 0 until ENCOUNTER_MAP_COLUMNS) {
                when (template.cell(x, y)) {
                    EncounterMapCell.FLOOR -> layer.fillRect(x * tile, y * tile, tile, tile, colors.floor)
                    EncounterMapCell.WALL -> layer.fillRect(x * tile, y * tile, tile, tile, colors.wall)
                    EncounterMapCell.OBJECT -> {
                        val radius = min(TABLE_RADIUS_PX, tile / 4)
                        layer.fillRoundRect(x * tile + 0.5, y * tile + 0.5, tile - 1, tile - 1, radius, colors.table)
                        layer.strokeRoundRect(x * tile + 0.5, y * tile + 0.5, tile - 1, tile - 1, radius, colors.wall, 1.0)
                    }
                }
            }
        }
        for (i in 0..ENCOUNTER_MAP_COLUMNS) layer.fillRect(i * tile, 0.0, 1.0, heightPx, colors.grid, GRID_ALPHA)
        for (j in 0..ENCOUNTER_MAP_ROWS) layer.fillRect(0.0, j * tile, widthPx, 1.0, colors.grid, GRID_ALPHA)
        tableLabels.forEach { it.destroy() }
        tableLabels.clear()
        template.tableLabelTiles.forEachIndexed { index, cell ->
            val label = s.newLabel(tableLetter(index), colors.text, max(10.0, tile * 0.5))
            label.x = (cell % ENCOUNTER_MAP_COLUMNS + 0.5) * tile
            label.y = (cell / ENCOUNTER_MAP_COLUMNS + 0.5) * tile
            tableLabels += label
        }
        staticDirty = false
    }

    /** Draws the shape of one figure again only when the tile size, the facing or the "own" mark changed. */
    private fun updateShape(
        s: EncounterPixiScene,
        figure: CanvasFigure,
    ) {
        if (figure.shapeTile == tile && figure.shapeOwn == figure.own && figure.shapeFacing == figure.facing) return
        val g = figure.shape
        g.clear()
        val r = tile * FIGURE_DIAMETER / 2
        g.fillCircle(0.0, 0.0, r, colors.figureFill)
        g.strokeCircle(0.0, 0.0, r, colors.figureStroke, FIGURE_STROKE_PX)
        if (figure.own) g.strokeCircle(0.0, 0.0, r + OWN_RING_GAP_PX, colors.figureStroke, OWN_RING_PX)
        figure.facing?.let { g.fillPolygon(notch(it, r), colors.figureStroke) }
        if (figure.shapeTile != tile || figure.label == null) {
            figure.label?.destroy()
            figure.label = s.newLabel(figure.shownInitials, colors.text, max(9.0, tile * INITIALS_SIZE))
        }
        figure.shapeTile = tile
        figure.shapeOwn = figure.own
        figure.shapeFacing = figure.facing
    }

    private fun notch(
        facing: EncounterMapFacing,
        r: Double,
    ): DoubleArray {
        val base = r - 1.0
        val tip = r + NOTCH_TIP_PX
        val half = NOTCH_HALF_WIDTH_PX
        return when (facing) {
            EncounterMapFacing.NORTH -> doubleArrayOf(-half, -base, half, -base, 0.0, -tip)
            EncounterMapFacing.SOUTH -> doubleArrayOf(-half, base, half, base, 0.0, tip)
            EncounterMapFacing.EAST -> doubleArrayOf(base, -half, base, half, tip, 0.0)
            EncounterMapFacing.WEST -> doubleArrayOf(-base, -half, -base, half, -tip, 0.0)
        }
    }

    internal companion object {
        const val LOAD_TIMEOUT_MS = 8_000
        const val MAX_FIGURES = 25
        const val MAX_RESOLUTION = 2.0
        const val MIN_INIT_WIDTH_PX = 288
        const val FIGURE_DIAMETER = 0.72
        const val FIGURE_STROKE_PX = 1.5
        const val OWN_RING_GAP_PX = 2.0
        const val OWN_RING_PX = 2.0
        const val NOTCH_TIP_PX = 3.5
        const val NOTCH_HALF_WIDTH_PX = 3.0
        const val GRID_ALPHA = 0.08
        const val TABLE_RADIUS_PX = 6.0
        const val INITIALS_SIZE = 0.3
    }
}
