package network.lapis.cloud.client.encounter

import kotlinx.browser.document
import kotlinx.browser.window
import network.lapis.cloud.shared.domain.EncounterProfile
import org.w3c.dom.HTMLCanvasElement

/**
 * V1.9.360 (encounter stage 3, wave 3) -- what draws the picture of the grid map. Two implementations: the DOM board
 * ([EncounterMapView], always there: it carries the keyboard, the click, the screen reader and the fallback) and the canvas
 * ([EncounterCanvasRenderer], a pure picture behind the transparent DOM tiles, WebGL via Pixi.js).
 */
internal interface EncounterMapRenderer {
    fun render(model: EncounterMapModel)

    fun dispose()
}

/** What actually draws the pictures of the figures: the Pixi canvas or the plain DOM figures. */
internal enum class EncounterMapRendering { CANVAS, DOM }

/** The viewer's own choice of the map display ("Kartendarstellung"). Lives in the room object only: never stored, never sent. */
internal enum class EncounterMapRenderingChoice { GRAPHIC, SIMPLE }

/** Everything the choice depends on, except the WebGL probe (that one is lazy, see [EncounterMapRendererSelector.select]). */
internal data class EncounterMapRendererInputs(
    val profile: EncounterProfile,
    val mapEnabled: Boolean,
    val prefersReducedMotion: Boolean,
    /** Windows high contrast / forced colours: a canvas ignores system colours, so the DOM board (which honours them) stays. */
    val forcedColors: Boolean,
    val choice: EncounterMapRenderingChoice,
    /** The canvas failed once in this room (load, init, lost context, exception): no second attempt until the room is left. */
    val canvasFailedInRoom: Boolean,
)

internal object EncounterMapRendererSelector {
    /**
     * [EncounterMapRendering.CANVAS] only for an ASSEMBLY room with the map on, motion allowed, no forced colours, the graphic choice, no earlier
     * failure AND a WebGL context. [webGl] is asked LAST and only when everything else already says canvas, so a church-service room (or a
     * person who asked for the simple display) never creates a WebGL context at all.
     */
    fun select(
        inputs: EncounterMapRendererInputs,
        webGl: () -> Boolean,
    ): EncounterMapRendering {
        val wanted =
            inputs.profile == EncounterProfile.ASSEMBLY &&
                inputs.mapEnabled &&
                !inputs.prefersReducedMotion &&
                !inputs.forcedColors &&
                inputs.choice == EncounterMapRenderingChoice.GRAPHIC &&
                !inputs.canvasFailedInRoom
        return if (wanted && webGl()) EncounterMapRendering.CANVAS else EncounterMapRendering.DOM
    }
}

/** The graphic display is offered at all (the switch exists) only for an assembly room with the map on. */
internal fun encounterMapGraphicOffered(
    profile: EncounterProfile,
    mapEnabled: Boolean,
): Boolean = profile == EncounterProfile.ASSEMBLY && mapEnabled

/**
 * Whether the browser can make a WebGL context. The probe context is given back at once (`WEBGL_lose_context`) and the throw-away canvas is
 * never attached to the page: a map layer, the camera filter and the member map must not run into "too many active WebGL contexts".
 */
internal fun probeWebGl(): Boolean =
    try {
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        val gl: dynamic = canvas.asDynamic().getContext("webgl2") ?: canvas.asDynamic().getContext("webgl")
        if (gl == null) {
            false
        } else {
            gl.getExtension("WEBGL_lose_context")?.loseContext()
            true
        }
    } catch (_: Throwable) {
        false
    }

/**
 * The browser seams of the room's map rendering: which loader brings Pixi, what the system preferences say, whether WebGL exists. The room
 * takes one of these; a test hands in fakes (no real chunk, no real WebGL, preferences moved by hand).
 */
internal class EncounterMapRenderingEnv(
    val loader: EncounterPixiLoader = productionPixiLoader,
    val reducedMotion: () -> Boolean = { window.matchMedia("(prefers-reduced-motion: reduce)").matches },
    val forcedColors: () -> Boolean = { window.matchMedia("(forced-colors: active)").matches },
    val webGl: () -> Boolean = ::probeWebGl,
    /** Calls the listener whenever one of the two system preferences changes; returns what stops it. */
    val onPreferenceChange: (listener: () -> Unit) -> (() -> Unit) = ::browserPreferenceChange,
    val canvas: EncounterCanvasPlatform = EncounterCanvasPlatform(),
)

private fun browserPreferenceChange(listener: () -> Unit): () -> Unit {
    val handler: (org.w3c.dom.events.Event) -> Unit = { listener() }
    val queries = listOf("(prefers-reduced-motion: reduce)", "(forced-colors: active)").map { window.matchMedia(it).asDynamic() }
    queries.forEach { it.addEventListener("change", handler) }
    return { queries.forEach { it.removeEventListener("change", handler) } }
}
