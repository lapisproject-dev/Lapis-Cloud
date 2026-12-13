package network.lapis.cloud.client.encounter

import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.delay
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import org.w3c.dom.events.KeyboardEvent
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V1.9.360 -- the REAL Pixi.js 8 under the Karma Chrome (SwiftShader software WebGL): the renderer initialises, draws the map, adds no
 * accessibility layer to the page, writes nothing to the console or to storage, and frees its WebGL context. The test bundle may include Pixi
 * statically (`require`); the production bundle never does (`verifyPixiLazyChunk`, the privacy tripwire).
 *
 * Without a WebGL context at all (a machine whose Chrome has not even the software rasteriser) the tests return early, like the camera-filter
 * test; the run then says so in its output line `PIXI-SMOKE skipped`.
 */
class EncounterCanvasPixiSmokeTest {
    private val hall = EncounterMapTemplates.of(EncounterRoomLayout.HALL, false)!!

    private fun realPixiLoader(): EncounterPixiLoader =
        EncounterPixiLoader {
            js("require('pixi.js/unsafe-eval')")
            val module: dynamic = js("require('pixi.js')")
            Promise.resolve(PixiJsScene(module) as EncounterPixiScene)
        }

    @Test
    fun theRealPixiDrawsTheMap_addsNoAccessibilityLayer_andLeaksNothing(): Promise<Unit> =
        formTest {
            if (!probeWebGl()) {
                println("PIXI-SMOKE skipped: no WebGL in this browser")
                return@formTest
            }
            val board = mountedBoard(384)
            var ready = false
            var failed = false
            val renderer =
                EncounterCanvasRenderer(
                    host = board,
                    template = hall,
                    loader = realPixiLoader(),
                    onReady = { ready = true },
                    onFailed = { failed = true },
                )
            val calls = mutableListOf<String>()
            val undo = installEncounterPrivacySpies(calls)
            var undone = false
            try {
                renderer.render(canvasModel(hall, canvasPerson("me", 3, 3), canvasPerson("c2", 5, 5, initials = "CD")))
                renderer.start()
                awaitUntil("the real renderer drew its first picture (or failed)", timeoutMs = 30_000) { ready || failed }
                assertFalse(failed, "the real Pixi must start under SwiftShader")
                val canvas = board.firstElementChild as org.w3c.dom.HTMLCanvasElement
                assertEquals("lapis-encounter-map__canvas", canvas.className)
                assertEquals("true", canvas.getAttribute("aria-hidden"))
                assertTrue(canvas.width >= 384, "the drawing buffer has the size of the board")
                // a Tab key must not make Pixi add accessibility elements to the page
                val divsBefore = document.body!!.querySelectorAll("div").length
                val tab: KeyboardEvent = js("new KeyboardEvent('keydown', { key: 'Tab', code: 'Tab', keyCode: 9, bubbles: true })")
                window.dispatchEvent(tab)
                document.dispatchEvent(tab)
                delay(300)
                assertEquals(divsBefore, document.body!!.querySelectorAll("div").length, "no accessibility divs from Pixi")
                assertEquals(0, document.body!!.querySelectorAll("[id^='accessibility']").length)
                // glide a figure: frames run on the real timer and end
                renderer.render(canvasModel(hall, canvasPerson("me", 4, 3), canvasPerson("c2", 5, 5, initials = "CD")))
                delay(400)
                assertTrue(renderer.drawCountForTest >= 2)
                val drawsAtRest = renderer.drawCountForTest
                delay(300)
                assertEquals(drawsAtRest, renderer.drawCountForTest, "no frame loop at rest")
                undo()
                undone = true
                assertEquals(emptyList(), calls, "the real Pixi writes nothing to the console, storage, cookies or the network")
                renderer.dispose()
                assertNull(canvas.parentNode, "the canvas is gone from the page")
                println("PIXI-SMOKE ran: real Pixi initialised, drew ${renderer.drawCountForTest} frames")
            } finally {
                if (!undone) undo()
                renderer.dispose()
                unmount(board)
            }
        }

    /** The production loader itself: the dynamic `import()` chain (polyfill first, then the library) yields a scene. */
    @Test
    fun theProductionLoader_importsPixiDynamically(): Promise<Unit> =
        formTest {
            if (!probeWebGl()) {
                println("PIXI-SMOKE skipped: no WebGL in this browser")
                return@formTest
            }
            var scene: EncounterPixiScene? = null
            var error: String? = null
            productionPixiLoader.load().then({ scene = it }, { error = it.toString() })
            awaitUntil("the dynamic import settled", timeoutMs = 30_000) { scene != null || error != null }
            println("PIXI-SMOKE production loader: ${if (scene != null) "loaded" else "failed: $error"}")
            assertTrue(scene != null, "the dynamic import of pixi.js failed: $error")
        }

    /**
     * V1.9.368 -- the production loader (dynamic ESM `import()`, NOT `require`) with the real renderer must really draw: WebGL `drawElements`
     * is called at least once after the first picture. The `require` tests above cannot see missing Graphics/Text pipes.
     */
    @Test
    fun theProductionLoader_realRenderer_issuesDrawElements_andDoesNotFail(): Promise<Unit> =
        formTest {
            if (!probeWebGl()) {
                println("PIXI-SMOKE skipped: no WebGL in this browser")
                return@formTest
            }
            val board = mountedBoard(384)
            var ready = false
            var failed = false
            var drawCalls = 0
            var hookError: String? = null
            val hook: dynamic =
                js(
                    "(function(gl, cb){ var o = gl.drawElements; gl.drawElements = function(){ cb(); return o.apply(gl, arguments); }; })",
                )
            val renderer =
                EncounterCanvasRenderer(
                    host = board,
                    template = hall,
                    loader = productionPixiLoader,
                    onReady = {
                        val canvas = board.firstElementChild as org.w3c.dom.HTMLCanvasElement
                        val gl: dynamic = canvas.getContext("webgl2") ?: canvas.getContext("webgl")
                        if (gl == null) {
                            hookError = "no webgl2/webgl context on the renderer canvas"
                        } else {
                            hook(gl, { drawCalls++ })
                        }
                        ready = true
                    },
                    onFailed = { failed = true },
                )
            try {
                renderer.render(canvasModel(hall, canvasPerson("me", 3, 3), canvasPerson("c2", 5, 5, initials = "CD")))
                renderer.start()
                awaitUntil("the production renderer is ready (or failed)", timeoutMs = 30_000) { ready || failed }
                assertFalse(failed, "the production renderer must not fall into the failed state (ESM side-effect pipes missing?)")
                assertFalse(renderer.isFailedForTest)
                assertNull(hookError, hookError)
                renderer.render(canvasModel(hall, canvasPerson("me", 4, 3), canvasPerson("c2", 5, 5, initials = "CD")))
                delay(600)
                println("PIXI-SMOKE production ran: drawElements=$drawCalls")
                assertTrue(drawCalls >= 1, "expected at least one drawElements; Graphics/Text pipes are missing (ESM pruning)")
                assertTrue(renderer.drawCountForTest >= 2)
            } finally {
                renderer.dispose()
                unmount(board)
            }
        }
}
