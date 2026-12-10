package network.lapis.cloud.client.encounter

import kotlinx.coroutines.delay
import network.lapis.cloud.client.allOf
import network.lapis.cloud.client.answerWith
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.client.jsonOf
import network.lapis.cloud.client.routeOf
import network.lapis.cloud.client.rpcService
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.EncounterMapSelfDto
import network.lapis.cloud.shared.domain.EncounterMapSnapshotDto
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V1.9.360 -- the canvas map inside the real room: Pixi is asked for only when somebody opens the map, only for an assembly room with the map on,
 * and every way it can fail ends at the DOM board with the switch saying why -- once, with no second attempt in this room.
 */
class EncounterCanvasRoomDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('zzz-kvision-assets/css/kv-style.css')")
                js("require('./theme.css')")
                true
            }
    }

    private val mapSpace = testSpace(profile = EncounterProfile.ASSEMBLY, roomLayout = EncounterRoomLayout.HALL, mapEnabled = true)
    private val me = testPerson("me", name = "Ich Selbst")
    private val berta = testPerson("c2", name = "Berta Beispiel")

    private suspend fun withRoom(
        fake: FakeRenderingEnv,
        space: network.lapis.cloud.shared.domain.EncounterSpaceDto = mapSpace,
        block: suspend (EncounterRoomRig, HTMLElement) -> Unit,
    ) {
        val snapshot = routeOf { rpcService<IEncounterSpaceService>().mapSnapshot("space-1") }
        withEncounterRoom(
            entry = testEntry(),
            peopleOf = { listOf(me, berta) },
            clock = { 1_000_000.0 },
            space = space,
            mapRenderingEnv = fake.env,
            extraRespond = { request ->
                if (request.rpcRoute == snapshot) {
                    request.answerWith(
                        jsonOf(
                            EncounterMapSnapshotDto.serializer(),
                            EncounterMapSnapshotDto(
                                "aa",
                                1,
                                listOf(EncounterMapPositionDto("c2", 3, 3, EncounterMapFacing.NORTH, "BB")),
                                EncounterMapSelfDto(onMap = false),
                            ),
                        ),
                    )
                } else {
                    null
                }
            },
            block = block,
        )
    }

    private fun HTMLElement.section() = querySelector(".lapis-encounter-map") as HTMLElement

    private fun HTMLElement.toggle() = querySelector(".lapis-encounter-map__display-button") as HTMLElement

    private fun HTMLElement.hint(): String? =
        toggle().getAttribute("aria-describedby")?.let { ownerDocument!!.getElementById(it)?.textContent }

    private fun HTMLElement.canvases() = allOf("canvas.lapis-encounter-map__canvas")

    private suspend fun openMap(
        rig: EncounterRoomRig,
        element: HTMLElement,
    ) {
        awaitUntil("the map section") { element.querySelector(".lapis-encounter-map") != null }
        awaitUntil("one figure") { element.allOf(".lapis-encounter-map__figure").size == 1 }
        rig.room.mapOverlayView!!.open()
    }

    /** Opens the map and runs frames until the canvas has drawn (the room then switches the DOM figures off). */
    private suspend fun openMapAndDraw(
        fake: FakeRenderingEnv,
        rig: EncounterRoomRig,
        element: HTMLElement,
    ) {
        openMap(rig, element)
        awaitUntil("the canvas renderer is initialised") { rig.room.canvasRendererView?.isReadyForTest == true }
        // the board of a layer that was hidden a moment ago gets its size from the observer: frames are run on every poll
        awaitUntil("the canvas is on") {
            fake.clock.runUntilIdle()
            element.section().classList.contains("lapis-encounter-map--graphic")
        }
    }

    @Test
    fun pixiIsNotLoadedWhenTheRoomIsEntered_onlyWhenTheMapIsOpened_andThenOnce(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv()
            withRoom(fake) { rig, element ->
                awaitUntil("the map section") { element.querySelector(".lapis-encounter-map") != null }
                delay(200)
                assertEquals(0, fake.loader.loads, "no chunk request before the map is opened")
                assertEquals(0, fake.webGlProbes, "no WebGL context before the map is opened")
                assertEquals(0, element.canvases().size)
                awaitUntil("the switch is on offer") { element.toggle().textContent == "Kartendarstellung: Grafisch" }
                assertEquals("true", element.toggle().getAttribute("aria-pressed"))
                openMapAndDraw(fake, rig, element)
                assertEquals(1, fake.loader.loads)
                assertEquals(1, fake.webGlProbes)
                assertEquals(1, element.canvases().size)
                assertTrue(element.querySelector(".lapis-encounter-map__board")!!.firstElementChild === element.canvases()[0])
                // closing and opening again does not load again
                rig.room.mapOverlayView!!.close()
                rig.room.mapOverlayView!!.open()
                delay(100)
                assertEquals(1, fake.loader.loads)
                assertEquals(1, fake.webGlProbes)
            }
        }

    private suspend fun assertFellBackToTheDomBoard(
        fake: FakeRenderingEnv,
        rig: EncounterRoomRig,
        element: HTMLElement,
    ) {
        awaitUntil("the room went back to the DOM board") {
            rig.room.canvasRendererView == null && element.toggle().getAttribute("aria-disabled") == "true"
        }
        assertFalse(element.section().classList.contains("lapis-encounter-map--graphic"))
        assertEquals(0, element.canvases().size, "no canvas stays in the page")
        assertEquals("Grafische Karte auf diesem Gerät nicht verfügbar", element.hint())
        assertEquals("false", element.toggle().getAttribute("aria-pressed"))
        assertTrue(element.allOf(".lapis-encounter-map__figure").isNotEmpty(), "the DOM figures are still there")
        // no second attempt: not by the switch, not by closing and opening the layer, not by a preference event
        val loads = fake.loader.loads
        element.toggle().click()
        rig.room.mapOverlayView!!.close()
        rig.room.mapOverlayView!!.open()
        fake.preferenceChanged()
        delay(150)
        assertEquals(loads, fake.loader.loads)
        assertNull(rig.room.canvasRendererView)
        fake.loader.scenes.forEach { assertEquals(1, it.destroyCount, "freed exactly once") }
    }

    @Test
    fun aChunkThatCannotBeLoaded_fallsBack(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv(loader = FakePixiLoader(FakeLoad.REJECT))
            withRoom(fake) { rig, element ->
                openMap(rig, element)
                assertFellBackToTheDomBoard(fake, rig, element)
                assertEquals(1, fake.loader.loads)
            }
        }

    @Test
    fun aChunkThatNeverArrives_fallsBackAfterEightSeconds(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv(loader = FakePixiLoader(FakeLoad.NEVER))
            withRoom(fake) { rig, element ->
                openMap(rig, element)
                awaitUntil("the load was asked for") { fake.loader.loads == 1 }
                assertNotNull(rig.room.canvasRendererView)
                fake.clock.advance(7_999.0)
                delay(50)
                assertNotNull(rig.room.canvasRendererView, "not yet")
                fake.clock.advance(1.0)
                assertFellBackToTheDomBoard(fake, rig, element)
                assertEquals(1, fake.loader.loads)
            }
        }

    @Test
    fun aRendererThatCannotStart_fallsBack(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv(loader = FakePixiLoader(initBehavior = FakeInit.REJECT))
            withRoom(fake) { rig, element ->
                openMap(rig, element)
                assertFellBackToTheDomBoard(fake, rig, element)
                assertEquals(1, fake.loader.loads)
            }
        }

    @Test
    fun aLostWebGlContext_fallsBack(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv()
            withRoom(fake) { rig, element ->
                openMapAndDraw(fake, rig, element)
                fake.loader.scene.canvas
                    .dispatchEvent(Event("webglcontextlost"))
                assertFellBackToTheDomBoard(fake, rig, element)
                assertEquals(1, fake.loader.loads)
            }
        }

    @Test
    fun anExceptionWhileDrawing_fallsBack_andTheRoomGoesOn(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv()
            withRoom(fake) { rig, element ->
                openMapAndDraw(fake, rig, element)
                fake.loader.scene.throwWhileDrawing = true
                rig.room.callbacks.onMap(
                    network.lapis.cloud.shared.domain.EncounterMapPacket.Delta(
                        "aa",
                        2,
                        listOf(EncounterMapPositionDto("c2", 4, 3, EncounterMapFacing.NORTH, "BB")),
                        emptyList(),
                    ),
                )
                fake.clock.runUntilIdle()
                assertFellBackToTheDomBoard(fake, rig, element)
                // the DOM board still follows the packets
                awaitUntil("the DOM figure moved") {
                    element
                        .querySelector(".lapis-encounter-map__figure")!!
                        .getAttribute("style")
                        .orEmpty()
                        .contains("--x: 4")
                }
            }
        }

    @Test
    fun reducedMotion_forcedColours_noWebGl_orAChurchService_neverLoadPixi(): Promise<Unit> =
        formTest {
            // reduced motion
            val reduced = FakeRenderingEnv(reduced = true)
            withRoom(reduced) { rig, element ->
                openMap(rig, element)
                awaitUntil("the switch says why") { element.hint() == "Grafische Karte ist wegen reduzierter Bewegung aus" }
                assertEquals("true", element.toggle().getAttribute("aria-disabled"))
                delay(100)
                assertEquals(0, reduced.loader.loads)
                assertEquals(0, reduced.webGlProbes, "ruled out before WebGL is even probed")
            }
            // forced colours
            val forced = FakeRenderingEnv(forced = true)
            withRoom(forced) { rig, element ->
                openMap(rig, element)
                awaitUntil("the switch says why") { element.hint() == "Grafische Karte auf diesem Gerät nicht verfügbar" }
                delay(100)
                assertEquals(0, forced.loader.loads)
                assertEquals(0, forced.webGlProbes)
            }
            // no WebGL
            val noGl = FakeRenderingEnv(webGl = false)
            withRoom(noGl) { rig, element ->
                openMap(rig, element)
                awaitUntil("the switch says why") { element.hint() == "Grafische Karte auf diesem Gerät nicht verfügbar" }
                delay(100)
                assertEquals(0, noGl.loader.loads)
                assertEquals(1, noGl.webGlProbes)
                assertEquals(0, element.canvases().size)
            }
            // a church service: no switch, no canvas, no probe
            val church = FakeRenderingEnv()
            withRoom(
                church,
                space = testSpace(profile = EncounterProfile.CHURCH_SERVICE, roomLayout = EncounterRoomLayout.HALL, mapEnabled = true),
            ) { rig, element ->
                delay(300)
                rig.room.mapOverlayView?.open()
                delay(200)
                assertEquals(0, church.loader.loads)
                assertEquals(0, church.webGlProbes)
                assertEquals(0, element.canvases().size)
                assertTrue(
                    element.querySelector(".lapis-encounter-map__display") == null ||
                        element.querySelector(".lapis-encounter-map__display")!!.getAttribute("hidden") != null ||
                        kotlinx.browser.window
                            .getComputedStyle(element.querySelector(".lapis-encounter-map__display")!!)
                            .display == "none",
                    "no switch in a church service",
                )
            }
        }

    @Test
    fun whenReducedMotionIsSwitchedOnWhileTheMapIsOpen_theCanvasGoesAtOnce(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv()
            withRoom(fake) { rig, element ->
                openMapAndDraw(fake, rig, element)
                val scene = fake.loader.scene
                fake.reduced = true
                fake.preferenceChanged()
                awaitUntil("the DOM board is back") { rig.room.canvasRendererView == null }
                assertEquals(1, scene.destroyCount)
                assertFalse(element.section().classList.contains("lapis-encounter-map--graphic"))
                assertEquals(0, element.canvases().size)
                awaitUntil("the switch says why") { element.hint() == "Grafische Karte ist wegen reduzierter Bewegung aus" }
                // and when the person allows motion again the choice is still "graphic": a new canvas starts (no failure happened)
                fake.reduced = false
                fake.preferenceChanged()
                awaitUntil("a second canvas started") { fake.loader.loads == 2 }
            }
        }

    @Test
    fun theSwitch_turnsTheCanvasOffAndOnAgain_withoutLeakingAScene(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv()
            withRoom(fake) { rig, element ->
                openMapAndDraw(fake, rig, element)
                val first = fake.loader.scene
                element.toggle().click()
                awaitUntil("simple") { rig.room.canvasRendererView == null }
                assertEquals(1, first.destroyCount)
                assertEquals(0, element.canvases().size)
                awaitUntil("the label says simple") { element.toggle().textContent == "Kartendarstellung: Einfach" }
                assertEquals("false", element.toggle().getAttribute("aria-pressed"))
                assertEquals("false", element.toggle().getAttribute("aria-disabled"), "a chosen simple display is no failure")
                element.toggle().click()
                awaitUntil("graphic again") { fake.loader.loads == 2 }
                awaitUntil("a second scene is ready") { rig.room.canvasRendererView?.isReadyForTest == true }
                fake.clock.runUntilIdle()
                assertEquals(1, fake.loader.scenes.count { it.destroyCount == 0 }, "one live scene at most")
                assertEquals(1, element.canvases().size)
            }
        }

    @Test
    fun leavingTheRoom_freesTheScene_andStopsListeningToThePreferences(): Promise<Unit> =
        formTest {
            val fake = FakeRenderingEnv()
            withRoom(fake) { rig, element ->
                openMapAndDraw(fake, rig, element)
                assertEquals(1, fake.listeners.size)
                val scene = fake.loader.scene
                rig.room.dispose()
                assertEquals(1, scene.destroyCount)
                assertEquals(0, fake.listeners.size)
                assertNull(rig.room.canvasRendererView)
                assertEquals(0, fake.clock.frames.size)
            }
        }

    @Test
    fun aNewRoomStartsFresh_theFailureOfTheLastOneIsNotRemembered(): Promise<Unit> =
        formTest {
            val failing = FakeRenderingEnv(loader = FakePixiLoader(FakeLoad.REJECT))
            withRoom(failing) { rig, element ->
                openMap(rig, element)
                awaitUntil("fell back") { rig.room.canvasRendererView == null && failing.loader.loads == 1 }
            }
            val healthy = FakeRenderingEnv()
            withRoom(healthy) { rig, element ->
                openMapAndDraw(healthy, rig, element)
                assertEquals(1, healthy.loader.loads)
                assertEquals("false", element.toggle().getAttribute("aria-disabled"))
            }
        }
}
