package network.lapis.cloud.client.encounter

import org.w3c.dom.HTMLCanvasElement
import kotlin.js.Promise

/**
 * V1.9.360 -- the narrow surface of Pixi.js the canvas map uses. [EncounterCanvasRenderer] talks to THESE interfaces only; the one class that
 * touches the library is [PixiJsScene] (below), which gets the module object from [EncounterPixiLoader] -- Pixi is never a static import
 * (no `@JsModule("pixi.js")` anywhere in `jsMain`: that would pull the whole library into the main bundle). A test supplies a fake scene.
 */
internal interface EncounterPixiNode {
    var x: Double
    var y: Double
    var alpha: Double

    /** Frees the node and takes it off the stage. */
    fun destroy()
}

/** Drawing in one call per shape (fill and outline together), colours as `0xRRGGBB`. */
internal interface EncounterPixiGraphics : EncounterPixiNode {
    fun clear()

    fun fillRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        color: Int,
        alpha: Double = 1.0,
    )

    fun fillRoundRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        radius: Double,
        color: Int,
    )

    fun strokeRoundRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        radius: Double,
        color: Int,
        width: Double,
    )

    fun fillCircle(
        cx: Double,
        cy: Double,
        radius: Double,
        color: Int,
    )

    fun strokeCircle(
        cx: Double,
        cy: Double,
        radius: Double,
        color: Int,
        width: Double,
    )

    /** [points] = x0, y0, x1, y1, ... */
    fun fillPolygon(
        points: DoubleArray,
        color: Int,
    )
}

/** A text centred on its position. */
internal interface EncounterPixiLabel : EncounterPixiNode {
    var text: String
}

internal class EncounterPixiInit(
    val widthPx: Double,
    val heightPx: Double,
    /** Already capped (at most 2). */
    val resolution: Double,
)

internal interface EncounterPixiScene {
    /** Creates the WebGL renderer. Rejects when WebGL cannot be had. */
    fun init(options: EncounterPixiInit): Promise<Unit>

    val canvas: HTMLCanvasElement

    fun resize(
        widthPx: Double,
        heightPx: Double,
    )

    fun newGraphics(): EncounterPixiGraphics

    fun newLabel(
        text: String,
        color: Int,
        sizePx: Double,
    ): EncounterPixiLabel

    fun render()

    /** Frees the renderer, the WebGL context and every node; removes the canvas from the page. */
    fun destroy()
}

private fun construct(
    ctor: dynamic,
    arg: dynamic,
): dynamic = js("new ctor(arg)")

private fun obj(): dynamic = js("({})")

/**
 * The Pixi.js 8 adapter. [pixi] is the module object (`import('pixi.js')`). Pixi is told to do nothing beyond drawing: no ticker (a frame is
 * drawn only when [EncounterCanvasRenderer] asks), no hello line in the console, no pointer events, and NO accessibility system (Pixi's own
 * accessibility layer would add focusable `div`s to the page and start on the first Tab key; the DOM board is the accessible control).
 */
internal class PixiJsScene(
    private val pixi: dynamic,
) : EncounterPixiScene {
    private var app: dynamic = null

    override val canvas: HTMLCanvasElement get() = app.canvas.unsafeCast<HTMLCanvasElement>()

    override fun init(options: EncounterPixiInit): Promise<Unit> {
        val application = construct(pixi.Application, undefined)
        app = application
        val features = obj()
        features.move = false
        features.globalMove = false
        features.click = false
        features.wheel = false
        val accessibility = obj()
        accessibility.enabledByDefault = false
        accessibility.activateOnTab = false
        accessibility.deactivateOnMouseMove = false
        val o = pixiInitOptions(options)
        o.eventFeatures = features
        o.accessibilityOptions = accessibility
        return application.init(o).unsafeCast<Promise<Unit>>().then { application.stage.eventMode = "none" }
    }

    override fun resize(
        widthPx: Double,
        heightPx: Double,
    ) {
        app.renderer.resize(widthPx, heightPx)
    }

    override fun newGraphics(): EncounterPixiGraphics {
        val g = construct(pixi.Graphics, undefined)
        g.eventMode = "none"
        app.stage.addChild(g)
        return PixiJsGraphics(g)
    }

    override fun newLabel(
        text: String,
        color: Int,
        sizePx: Double,
    ): EncounterPixiLabel {
        val style = obj()
        style.fontFamily = "system-ui, -apple-system, 'Segoe UI', Roboto, sans-serif"
        style.fontSize = sizePx
        style.fontWeight = "600"
        style.fill = color
        val options = obj()
        options.text = text
        options.style = style
        val t = construct(pixi.Text, options)
        t.anchor.set(0.5)
        t.eventMode = "none"
        app.stage.addChild(t)
        return PixiJsLabel(t)
    }

    override fun render() {
        app.render()
    }

    override fun destroy() {
        val current = app ?: return
        app = null
        val renderer = obj()
        renderer.removeView = true
        val children = obj()
        children.children = true
        runCatching { current.destroy(renderer, children) }
    }
}

/** The options object of `Application.init` (without the two nested option groups [PixiJsScene] adds). Kept apart so a test can read it. */
internal fun pixiInitOptions(options: EncounterPixiInit): dynamic {
    val o = obj()
    o.preference = "webgl"
    o.autoStart = false
    o.sharedTicker = false
    o.antialias = true
    o.backgroundAlpha = 0
    o.resolution = options.resolution
    o.autoDensity = true
    o.hello = false
    o.width = options.widthPx
    o.height = options.heightPx
    return o
}

private open class PixiJsNode(
    val node: dynamic,
) : EncounterPixiNode {
    override var x: Double
        get() = node.x as Double
        set(value) {
            node.x = value
        }
    override var y: Double
        get() = node.y as Double
        set(value) {
            node.y = value
        }
    override var alpha: Double
        get() = node.alpha as Double
        set(value) {
            node.alpha = value
        }

    override fun destroy() {
        runCatching { node.destroy() }
    }
}

private fun fillStyle(
    color: Int,
    alpha: Double,
): dynamic {
    val s = obj()
    s.color = color
    s.alpha = alpha
    return s
}

private fun strokeStyle(
    color: Int,
    width: Double,
): dynamic {
    val s = obj()
    s.width = width
    s.color = color
    return s
}

private class PixiJsGraphics(
    private val g: dynamic,
) : PixiJsNode(g),
    EncounterPixiGraphics {
    override fun clear() {
        g.clear()
    }

    override fun fillRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        color: Int,
        alpha: Double,
    ) {
        g.rect(x, y, w, h)
        g.fill(fillStyle(color, alpha))
    }

    override fun fillRoundRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        radius: Double,
        color: Int,
    ) {
        g.roundRect(x, y, w, h, radius)
        g.fill(fillStyle(color, 1.0))
    }

    override fun strokeRoundRect(
        x: Double,
        y: Double,
        w: Double,
        h: Double,
        radius: Double,
        color: Int,
        width: Double,
    ) {
        g.roundRect(x, y, w, h, radius)
        g.stroke(strokeStyle(color, width))
    }

    override fun fillCircle(
        cx: Double,
        cy: Double,
        radius: Double,
        color: Int,
    ) {
        g.circle(cx, cy, radius)
        g.fill(fillStyle(color, 1.0))
    }

    override fun strokeCircle(
        cx: Double,
        cy: Double,
        radius: Double,
        color: Int,
        width: Double,
    ) {
        g.circle(cx, cy, radius)
        g.stroke(strokeStyle(color, width))
    }

    override fun fillPolygon(
        points: DoubleArray,
        color: Int,
    ) {
        g.poly(points.toTypedArray())
        g.fill(fillStyle(color, 1.0))
    }
}

private class PixiJsLabel(
    private val t: dynamic,
) : PixiJsNode(t),
    EncounterPixiLabel {
    override var text: String
        get() = t.text as String
        set(value) {
            t.text = value
        }
}
