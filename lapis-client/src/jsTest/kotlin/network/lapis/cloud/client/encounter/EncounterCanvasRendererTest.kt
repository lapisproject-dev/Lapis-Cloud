package network.lapis.cloud.client.encounter

import kotlinx.browser.document
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.shared.domain.EncounterMapTemplate
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V1.9.360 -- the canvas renderer against a fake Pixi scene: the picture, the motion, the frame discipline, and every way it can fail (it must
 * fail once, quietly, and free what it holds). Time, frames and timers are driven by hand ([ManualPlatform]).
 */
class EncounterCanvasRendererTest {
    private val hall = EncounterMapTemplates.of(EncounterRoomLayout.HALL, false)!!
    private val theatre = EncounterMapTemplates.of(EncounterRoomLayout.HALL, true)!!

    private class Rig(
        val board: HTMLElement,
        val loader: FakePixiLoader,
        val clock: ManualPlatform,
        val renderer: EncounterCanvasRenderer,
        private val counters: IntArray,
    ) {
        val readyCalls: Int get() = counters[0]
        val failedCalls: Int get() = counters[1]
    }

    private fun rig(
        loader: FakePixiLoader = FakePixiLoader(),
        template: EncounterMapTemplate = hall,
        widthPx: Int = 384,
        timeoutMs: Int = 8_000,
        configure: (ManualPlatform) -> Unit = {},
    ): Rig {
        val board = mountedBoard(widthPx)
        val clock = ManualPlatform().also(configure)
        val counters = IntArray(2)
        val renderer =
            EncounterCanvasRenderer(
                host = board,
                template = template,
                loader = loader,
                platform = clock.platform,
                onReady = { counters[0]++ },
                onFailed = { counters[1]++ },
                loadTimeoutMs = timeoutMs,
            )
        return Rig(board, loader, clock, renderer, counters)
    }

    private suspend fun Rig.started() {
        renderer.start()
        awaitUntil("the renderer is initialised") { renderer.isReadyForTest || renderer.isFailedForTest }
    }

    private fun Rig.finish() = unmount(board)

    @Test
    fun itLoadsOnce_putsTheCanvasFirstInTheBoard_andIsAPictureOnly(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.renderer.start() // a second start does nothing
                assertEquals(1, r.loader.loads)
                val scene = r.loader.scene
                val canvas = scene.canvas
                assertTrue(r.board.firstChild === canvas, "the canvas is the first child of the board")
                assertEquals("true", canvas.getAttribute("aria-hidden"))
                assertEquals("none", canvas.style.getPropertyValue("pointer-events"))
                assertEquals("lapis-encounter-map__canvas", canvas.className)
                assertEquals(
                    emptyList(),
                    (0 until canvas.attributes.length).map { canvas.attributes.item(it)!!.name }.filter {
                        it == "role" || it == "title" || it == "aria-label" || it == "tabindex" || it.startsWith("data-")
                    },
                )
                val init = scene.initOptions!!
                assertEquals(1.0, init.resolution)
                assertEquals(384.0, init.widthPx)
                assertEquals(256.0, init.heightPx)
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun theResolutionIsCappedAtTwo(): Promise<Unit> =
        formTest {
            val r = rig { it.devicePixelRatio = 3.0 }
            try {
                r.started()
                assertEquals(
                    2.0,
                    r.loader.scene.initOptions!!
                        .resolution,
                )
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun theFirstFrameDrawsAndTellsTheRoom_andTheIdleCanvasAsksForNoFrame(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3), canvasPerson("c2", 4, 3, initials = "CD")))
                r.started()
                assertEquals(0, r.readyCalls, "not before something was drawn")
                assertTrue(r.clock.runFrame())
                assertEquals(1, r.readyCalls)
                assertEquals(1, r.renderer.drawCountForTest)
                assertEquals(0, r.clock.runUntilIdle(), "nothing moves: no further frame is asked for")
                assertEquals(1, r.loader.scene.renders)
                // an unchanged model draws one more frame but starts no loop
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3), canvasPerson("c2", 4, 3, initials = "CD")))
                assertEquals(1, r.clock.runUntilIdle())
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun aStepGlidesOverSeveralFrames_thenTheFrameChainEnds(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.clock.runUntilIdle()
                val figure =
                    r.loader.scene.figureShapes
                        .first()
                val tile = 384.0 / 12
                assertEquals(3.5 * tile, figure.x)
                r.renderer.render(canvasModel(hall, canvasPerson("me", 4, 3)))
                assertTrue(r.clock.runFrame())
                assertEquals(3.5 * tile, figure.x, "the glide starts where the figure was")
                r.clock.now += 80.0
                assertTrue(r.clock.runFrame())
                // 1 - (1 - 0.5)^3 = 0.875 of one tile
                assertTrue(kotlin.math.abs(figure.x - (3.5 + 0.875) * tile) < 0.001, "eased half way: ${figure.x}")
                r.clock.now += 100.0
                r.clock.runUntilIdle()
                assertEquals(4.5 * tile, figure.x)
                assertEquals(0, r.clock.frames.size)
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun aJumpOfMoreThanTwoTiles_standsAtTheTargetAndFadesIn(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 1, 1)))
                r.started()
                r.clock.runUntilIdle()
                val figure =
                    r.loader.scene.figureShapes
                        .first()
                r.renderer.render(canvasModel(hall, canvasPerson("me", 8, 5)))
                r.clock.runFrame()
                val tile = 384.0 / 12
                assertEquals(8.5 * tile, figure.x, "no glide across the room")
                assertEquals(5.5 * tile, figure.y)
                assertEquals(0.0, figure.alpha)
                r.clock.now += 60.0
                r.clock.runFrame()
                assertTrue(kotlin.math.abs(figure.alpha - 0.5) < 0.001)
                r.clock.now += 100.0
                r.clock.runUntilIdle()
                assertEquals(1.0, figure.alpha)
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun withReducedMotion_aFigureIsSetAtOnce(): Promise<Unit> =
        formTest {
            val r = rig { it.reduced = true }
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.clock.runUntilIdle()
                r.renderer.render(canvasModel(hall, canvasPerson("me", 4, 3)))
                assertEquals(1, r.clock.runUntilIdle(), "one frame, no glide")
                assertEquals(
                    4.5 * (384.0 / 12),
                    r.loader.scene.figureShapes
                        .first()
                        .x,
                )
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun aHiddenTabDrawsNothing_andTheReturnDrawsOnce(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.clock.runUntilIdle()
                val before = r.renderer.drawCountForTest
                r.clock.hidden = true
                r.renderer.render(canvasModel(hall, canvasPerson("me", 4, 3)))
                r.clock.runUntilIdle()
                assertEquals(before, r.renderer.drawCountForTest, "no draw while hidden")
                r.clock.hidden = false
                document.dispatchEvent(Event("visibilitychange"))
                r.clock.runUntilIdle()
                assertTrue(r.renderer.drawCountForTest > before)
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun initialsAreWrittenOnlyWhenTheyChange_andOnlyOwnFigureHasTheRing(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3), canvasPerson("c2", 5, 3, initials = "CD")))
                r.started()
                r.clock.runUntilIdle()
                val scene = r.loader.scene
                val own = scene.figureShapes[0]
                val other = scene.figureShapes[1]
                val ownLabel = scene.labels.first { it.text == "AB" }
                val writesBefore = ownLabel.textWrites
                repeat(3) {
                    r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3), canvasPerson("c2", 5, 3, initials = "CD")))
                    r.clock.runUntilIdle()
                }
                assertEquals(writesBefore, ownLabel.textWrites, "an unchanged text is never written again")
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3, initials = "XY"), canvasPerson("c2", 5, 3, initials = "CD")))
                r.clock.runUntilIdle()
                assertEquals("XY", ownLabel.text)
                assertEquals(writesBefore + 1, ownLabel.textWrites)
                val ownRing = own.ops.count { it.startsWith("strokeCircle") }
                val otherRing = other.ops.count { it.startsWith("strokeCircle") }
                assertEquals(2, ownRing, "outline plus ring")
                assertEquals(1, otherRing, "outline only")
                // the fill and the outline colour are the same for both: the own figure is told apart by the ring, never by colour alone
                assertEquals(
                    own.ops
                        .first {
                            it.startsWith("fillCircle")
                        }.substringAfter("color="),
                    other.ops.first { it.startsWith("fillCircle") }.substringAfter("color="),
                )
                assertTrue(
                    own.ops.any { it.startsWith("fillPolygon") } && other.ops.any { it.startsWith("fillPolygon") },
                    "the notch of the facing",
                )
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun theLettersOfTheTablesAreDrawn(): Promise<Unit> =
        formTest {
            val r = rig(template = theatre)
            try {
                r.renderer.render(canvasModel(theatre, canvasPerson("me", 5, 4)))
                r.started()
                r.clock.runUntilIdle()
                val letters =
                    r.loader.scene.labels
                        .map { it.text }
                        .filter { it.length == 1 }
                assertEquals(listOf("A", "B", "C", "D"), letters.sorted())
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun atMostTwentyFiveFiguresAreDrawn_andAFigureThatLeavesIsFreed(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                val crowd = (0 until 40).map { canvasPerson("p$it", it % 12, it / 12 % 8) }
                r.renderer.render(canvasModel(hall, *crowd.toTypedArray()))
                r.started()
                r.clock.runUntilIdle()
                val scene = r.loader.scene
                assertEquals(25, scene.figureShapes.size)
                r.renderer.render(canvasModel(hall, *crowd.take(10).toTypedArray()))
                r.clock.runUntilIdle()
                assertEquals(15, scene.figureShapes.count { it.destroyed })
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun aClosedLayer_drawsNothing_untilTheBoardHasASize(): Promise<Unit> =
        formTest {
            val r = rig(widthPx = 0)
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.clock.runUntilIdle()
                assertEquals(0, r.renderer.drawCountForTest, "width 0: nothing is drawn")
                assertEquals(0, r.readyCalls)
                r.board.style.setProperty("width", "300px")
                awaitUntil("the size observer asked for a frame") { r.clock.frames.isNotEmpty() }
                r.clock.runUntilIdle()
                assertTrue(r.renderer.drawCountForTest >= 1)
                assertEquals(1, r.readyCalls)
                assertTrue(
                    r.loader.scene.resizes
                        .any { it.first == 300.0 && it.second == 200.0 },
                )
            } finally {
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun aThemeChange_redrawsWithTheNewColours(): Promise<Unit> =
        formTest {
            val r = rig()
            val root = document.documentElement as HTMLElement
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.clock.runUntilIdle()
                val floor =
                    r.loader.scene.graphics
                        .first()
                assertTrue(floor.ops.first().contains("color=${ManualPlatform.LIGHT.floor}"))
                r.clock.colors = ManualPlatform.DARK
                root.setAttribute("data-theme", "dark")
                awaitUntil("the theme observer asked for a frame") { r.clock.frames.isNotEmpty() }
                r.clock.runUntilIdle()
                assertTrue(
                    floor.ops.first().contains("color=${ManualPlatform.DARK.floor}"),
                    "the floor layer is drawn again in the dark colours",
                )
            } finally {
                root.removeAttribute("data-theme")
                r.renderer.dispose()
                r.finish()
            }
        }

    @Test
    fun disposeIsIdempotent_freesTheScene_removesTheCanvas_andCancelsTheFrame(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                val scene = r.loader.scene
                assertEquals(1, r.clock.frames.size)
                r.renderer.dispose()
                r.renderer.dispose()
                assertEquals(1, scene.destroyCount)
                assertNull(scene.canvas.parentNode)
                assertEquals(0, r.clock.frames.size)
                assertEquals(0, r.failedCalls, "a dispose is not a failure")
                r.renderer.render(canvasModel(hall, canvasPerson("me", 4, 3)))
                assertEquals(0, r.clock.frames.size, "a disposed renderer asks for nothing")
            } finally {
                r.finish()
            }
        }

    // ── failures: each one fails ONCE, frees what it holds, and never retries ────────────────────────────────

    private suspend fun assertFailedOnce(
        r: Rig,
        loadsAtMost: Int = 1,
    ) {
        awaitUntil("the renderer failed") { r.failedCalls >= 1 }
        assertEquals(1, r.failedCalls)
        assertTrue(r.renderer.isFailedForTest)
        assertEquals(0, r.readyCalls)
        assertTrue(r.loader.loads <= loadsAtMost)
        r.renderer.start()
        assertTrue(r.loader.loads <= loadsAtMost, "no second attempt")
        assertEquals(1, r.failedCalls)
        assertEquals(0, r.board.querySelectorAll("canvas").length, "no canvas stays in the page")
        r.loader.scenes.forEach { assertEquals(1, it.destroyCount, "the scene is freed exactly once") }
    }

    @Test
    fun aLoadThatRejects_failsOnce(): Promise<Unit> =
        formTest {
            val r = rig(FakePixiLoader(FakeLoad.REJECT))
            try {
                r.renderer.start()
                assertFailedOnce(r)
            } finally {
                r.finish()
            }
        }

    @Test
    fun aLoaderThatThrows_failsOnce(): Promise<Unit> =
        formTest {
            val r = rig(FakePixiLoader(FakeLoad.THROW))
            try {
                r.renderer.start()
                assertFailedOnce(r)
            } finally {
                r.finish()
            }
        }

    @Test
    fun aLoadThatNeverArrives_failsAfterTheTimeout_andALateArrivalIsFreed(): Promise<Unit> =
        formTest {
            val loader = FakePixiLoader(FakeLoad.MANUAL)
            val r = rig(loader, timeoutMs = 8_000)
            try {
                r.renderer.start()
                r.clock.advance(7_999.0)
                assertEquals(0, r.failedCalls)
                r.clock.advance(1.0)
                assertFailedOnce(r)
                loader.complete() // the chunk arrives after all: nobody wants it any more
                awaitUntil("the late scene was freed") { loader.scenes.size == 1 && loader.scenes[0].destroyCount == 1 }
                assertEquals(0, loader.scenes[0].renders)
            } finally {
                r.finish()
            }
        }

    @Test
    fun anInitThatRejects_failsOnce(): Promise<Unit> =
        formTest {
            val r = rig(FakePixiLoader(initBehavior = FakeInit.REJECT))
            try {
                r.renderer.start()
                assertFailedOnce(r)
            } finally {
                r.finish()
            }
        }

    @Test
    fun anInitThatThrows_failsOnce(): Promise<Unit> =
        formTest {
            val r = rig(FakePixiLoader(initBehavior = FakeInit.THROW))
            try {
                r.renderer.start()
                assertFailedOnce(r)
            } finally {
                r.finish()
            }
        }

    @Test
    fun aLostContext_failsOnce(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.clock.runUntilIdle()
                assertEquals(1, r.readyCalls)
                r.loader.scene.canvas
                    .dispatchEvent(Event("webglcontextlost"))
                assertEquals(1, r.failedCalls)
                assertEquals(1, r.loader.scene.destroyCount)
                assertEquals(0, r.clock.frames.size)
                // a second event after the failure is ignored
                r.loader.scene.canvas
                    .dispatchEvent(Event("webglcontextlost"))
                assertEquals(1, r.failedCalls)
            } finally {
                r.finish()
            }
        }

    @Test
    fun anExceptionWhileDrawing_failsOnce_notTheRoom(): Promise<Unit> =
        formTest {
            val r = rig()
            try {
                r.renderer.render(canvasModel(hall, canvasPerson("me", 3, 3)))
                r.started()
                r.clock.runUntilIdle()
                r.loader.scene.throwWhileDrawing = true
                r.renderer.render(canvasModel(hall, canvasPerson("me", 4, 3)))
                r.clock.runUntilIdle()
                assertEquals(1, r.failedCalls)
                assertEquals(1, r.loader.scene.destroyCount)
                assertNull(r.loader.scene.canvas.parentNode)
            } finally {
                r.finish()
            }
        }

    @Test
    fun theColourParserReadsTheTokens() {
        assertEquals(0xF4EFE6, parseCssColor(" #F4EFE6 "))
        assertEquals(0xAABBCC, parseCssColor("#abc"))
        assertEquals(0x3A4455, parseCssColor("rgb(58, 68, 85)"))
        assertNull(parseCssColor("red"))
        assertNull(parseCssColor("#12"))
        assertNull(parseCssColor("rgb(300, 0, 0)"))
        assertNotNull(readEncounterCanvasColors())
    }

    @Test
    fun theLightAndDarkPaletteKeepTheContrastOfTheDomBoard() {
        // seat-text on seat: #3B3121 on #E3D9C6 (light), #E8EAEE on #3A4455 (dark) -- both at least 4.5:1, as in theme.css
        assertTrue(contrast(0x3B3121, 0xE3D9C6) >= 4.5, "light ${contrast(0x3B3121, 0xE3D9C6)}")
        assertTrue(contrast(0xE8EAEE, 0x3A4455) >= 4.5, "dark ${contrast(0xE8EAEE, 0x3A4455)}")
        assertEquals(ManualPlatform.LIGHT.figureStroke, 0x3B3121)
        assertEquals(ManualPlatform.DARK.figureStroke, 0xE8EAEE)
        assertFalse(ManualPlatform.LIGHT.figureFill == ManualPlatform.LIGHT.figureStroke)
    }

    private fun luminance(rgb: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(rgb shr 16 and 0xFF) + 0.7152 * channel(rgb shr 8 and 0xFF) + 0.0722 * channel(rgb and 0xFF)
    }

    private fun contrast(
        a: Int,
        b: Int,
    ): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }
}
