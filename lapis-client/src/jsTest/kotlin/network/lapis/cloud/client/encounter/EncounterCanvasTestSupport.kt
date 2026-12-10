package network.lapis.cloud.client.encounter

import kotlinx.browser.document
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.EncounterMapTemplate
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLElement
import kotlin.js.Promise

/** A node of the fake Pixi scene: records what the canvas renderer did to it. */
internal open class FakePixiNode : EncounterPixiNode {
    override var x: Double = 0.0
    override var y: Double = 0.0
    override var alpha: Double = 1.0
    var destroyed = false

    override fun destroy() {
        destroyed = true
    }
}

internal class FakeGraphics(
    private val scene: FakePixiScene,
) : FakePixiNode(),
    EncounterPixiGraphics {
    /** Every drawing call as one line, e.g. `fillCircle r=8.6 color=227`. */
    val ops = mutableListOf<String>()
    var clears = 0

    private fun record(op: String) {
        if (scene.throwWhileDrawing) error("fake drawing failure")
        ops += op
    }

    override fun clear() {
        clears++
        ops.clear()
    }

    override fun fillRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        color: Int,
        alpha: Double,
    ) = record("fillRect color=$color alpha=$alpha")

    override fun fillRoundRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        radius: Double,
        color: Int,
    ) = record("fillRoundRect color=$color")

    override fun strokeRoundRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        radius: Double,
        color: Int,
        width: Double,
    ) = record("strokeRoundRect color=$color")

    override fun fillCircle(
        cx: Double,
        cy: Double,
        radius: Double,
        color: Int,
    ) = record("fillCircle r=$radius color=$color")

    override fun strokeCircle(
        cx: Double,
        cy: Double,
        radius: Double,
        color: Int,
        width: Double,
    ) = record("strokeCircle r=$radius color=$color width=$width")

    override fun fillPolygon(
        points: DoubleArray,
        color: Int,
    ) = record("fillPolygon n=${points.size / 2} color=$color")
}

internal class FakeLabel(
    initial: String,
    val color: Int,
) : FakePixiNode(),
    EncounterPixiLabel {
    var textWrites = 0
    override var text: String = initial
        set(value) {
            textWrites++
            field = value
        }
}

internal enum class FakeInit { RESOLVE, REJECT, NEVER, THROW }

internal class FakePixiScene(
    private val initBehavior: FakeInit = FakeInit.RESOLVE,
) : EncounterPixiScene {
    val graphics = mutableListOf<FakeGraphics>()
    val labels = mutableListOf<FakeLabel>()
    val resizes = mutableListOf<Pair<Double, Double>>()
    var initOptions: EncounterPixiInit? = null
    var renders = 0
    var destroyCount = 0
    var throwWhileDrawing = false
    override val canvas: HTMLCanvasElement = document.createElement("canvas") as HTMLCanvasElement

    override fun init(options: EncounterPixiInit): Promise<Unit> {
        initOptions = options
        return when (initBehavior) {
            FakeInit.RESOLVE -> Promise.resolve(Unit)
            FakeInit.REJECT -> Promise.reject(IllegalStateException("no webgl"))
            FakeInit.NEVER -> Promise { _, _ -> }
            FakeInit.THROW -> error("init threw")
        }
    }

    override fun resize(
        widthPx: Double,
        heightPx: Double,
    ) {
        resizes += widthPx to heightPx
    }

    override fun newGraphics(): EncounterPixiGraphics = FakeGraphics(this).also { graphics += it }

    override fun newLabel(
        text: String,
        color: Int,
        sizePx: Double,
    ): EncounterPixiLabel = FakeLabel(text, color).also { labels += it }

    override fun render() {
        if (throwWhileDrawing) error("fake render failure")
        renders++
    }

    override fun destroy() {
        destroyCount++
    }

    /** The graphics objects that are figures (everything except the floor layer, which is the first one). */
    val figureShapes: List<FakeGraphics> get() = graphics.drop(1)
}

internal enum class FakeLoad { RESOLVE, REJECT, NEVER, THROW, MANUAL }

/** A loader of fake scenes. [MANUAL][FakeLoad.MANUAL] keeps the promise open until [complete] (to test a load that arrives late). */
internal class FakePixiLoader(
    private val behavior: FakeLoad = FakeLoad.RESOLVE,
    private val initBehavior: FakeInit = FakeInit.RESOLVE,
) : EncounterPixiLoader {
    var loads = 0
    val scenes = mutableListOf<FakePixiScene>()
    private var resolveManual: ((EncounterPixiScene) -> Unit)? = null

    override fun load(): Promise<EncounterPixiScene> {
        loads++
        return when (behavior) {
            FakeLoad.RESOLVE -> Promise.resolve(newScene())
            FakeLoad.REJECT -> Promise.reject(IllegalStateException("chunk missing"))
            FakeLoad.NEVER -> Promise { _, _ -> }
            FakeLoad.THROW -> error("loader threw")
            FakeLoad.MANUAL -> Promise { resolve, _ -> resolveManual = { resolve(it) } }
        }
    }

    private fun newScene(): FakePixiScene = FakePixiScene(initBehavior).also { scenes += it }

    fun complete() {
        resolveManual?.invoke(newScene())
    }

    val scene: FakePixiScene get() = scenes.last()
}

/** The browser seams of the canvas renderer, driven by hand: a clock, a frame queue, timers. */
internal class ManualPlatform {
    var now = 1_000.0
    var hidden = false
    var reduced = false
    var devicePixelRatio = 1.0
    var colors = LIGHT

    class Timer(
        val at: Double,
        val action: () -> Unit,
        var cancelled: Boolean = false,
    )

    private var nextId = 1
    val frames = LinkedHashMap<Int, (Double) -> Unit>()
    val timers = mutableListOf<Timer>()

    val platform =
        EncounterCanvasPlatform(
            clock = { now },
            raf = { callback ->
                val id = nextId++
                frames[id] = callback
                id
            },
            cancelRaf = { id -> frames.remove(id) },
            isHidden = { hidden },
            reducedMotion = { reduced },
            after = { ms, action ->
                val timer = Timer(now + ms, action)
                timers += timer
                ({ timer.cancelled = true })
            },
            colors = { colors },
            devicePixelRatio = { devicePixelRatio },
        )

    /** Runs the oldest queued frame at the current time; `false` when none is queued. */
    fun runFrame(): Boolean {
        val key = frames.keys.firstOrNull() ?: return false
        val callback = frames.remove(key) ?: return false
        callback(now)
        return true
    }

    /** Moves the clock and fires the timers that are due. */
    fun advance(ms: Double) {
        now += ms
        timers.filter { !it.cancelled && it.at <= now }.forEach {
            it.cancelled = true
            it.action()
        }
    }

    /** Runs frames, one per [stepMs], until none is queued (at most [limit]); returns how many ran. */
    fun runUntilIdle(
        stepMs: Double = 16.0,
        limit: Int = 100,
    ): Int {
        var n = 0
        while (frames.isNotEmpty() && n < limit) {
            runFrame()
            n++
            now += stepMs
        }
        return n
    }

    companion object {
        val LIGHT = EncounterCanvasColors(0xF1EBDD, 0xB9AB8E, 0xB9AB8E, 0xE3D9C6, 0xE3D9C6, 0x3B3121, 0x3B3121)
        val DARK = EncounterCanvasColors(0x1D232C, 0x56637A, 0x56637A, 0x3A4455, 0x3A4455, 0xE8EAEE, 0xE8EAEE)
    }
}

/** A mounted board element of a fixed size, in the page (a canvas needs a real width). */
internal fun mountedBoard(widthPx: Int = 384): HTMLElement {
    val board = document.createElement("div") as HTMLElement
    board.style.setProperty("width", "${widthPx}px")
    board.style.setProperty("position", "relative")
    board.setAttribute("data-test-board", "true")
    document.body!!.appendChild(board)
    return board
}

internal fun unmount(element: HTMLElement) {
    element.parentNode?.removeChild(element)
}

internal fun canvasPerson(
    id: String,
    x: Int,
    y: Int,
    facing: EncounterMapFacing = EncounterMapFacing.SOUTH,
    initials: String = "AB",
) = EncounterMapPositionDto(id, x, y, facing, initials)

internal fun canvasModel(
    template: EncounterMapTemplate,
    vararg people: EncounterMapPositionDto,
    selfId: String = "me",
) = EncounterMapModel(
    template = template,
    people = people.toList(),
    selfId = selfId,
    selfOnMap = people.any { it.memberId == selfId },
    canWalk = true,
    status = "Reihe 1, Spalte 1",
    near = emptyList(),
    nearMore = 0,
)

/** The seams of the room's map rendering, in one place: a fake loader, preferences moved by hand, a WebGL answer, a manual clock. */
internal class FakeRenderingEnv(
    val loader: FakePixiLoader = FakePixiLoader(),
    var reduced: Boolean = false,
    var forced: Boolean = false,
    var webGl: Boolean = true,
) {
    val clock = ManualPlatform()
    var webGlProbes = 0
    val listeners = mutableListOf<() -> Unit>()

    val env =
        EncounterMapRenderingEnv(
            loader = loader,
            reducedMotion = { reduced },
            forcedColors = { forced },
            webGl = {
                webGlProbes++
                webGl
            },
            onPreferenceChange = { listener ->
                listeners += listener
                ({ listeners.remove(listener) })
            },
            canvas = clock.platform,
        )

    /** Tells the room that a system preference changed. */
    fun preferenceChanged() = listeners.toList().forEach { it() }
}
