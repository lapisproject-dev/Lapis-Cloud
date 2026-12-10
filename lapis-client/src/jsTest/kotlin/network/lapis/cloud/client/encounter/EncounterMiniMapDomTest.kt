package network.lapis.cloud.client.encounter

import kotlinx.coroutines.delay
import network.lapis.cloud.client.allOf
import network.lapis.cloud.client.answerWith
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.client.jsonOf
import network.lapis.cloud.client.mountedForm
import network.lapis.cloud.client.routeOf
import network.lapis.cloud.client.rpcService
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.EncounterMapSelfDto
import network.lapis.cloud.shared.domain.EncounterMapSnapshotDto
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V1.9.359 -- the small overview of the map in the control bar: the paint throttle, what the figures carry (and do not), the visibility rule
 * (switch AND not narrow AND layer closed), its place in the overflow order, nothing for a guest, and a tap opening the layer.
 */
class EncounterMiniMapDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('zzz-kvision-assets/css/kv-style.css')")
                js("require('@fortawesome/fontawesome-free/css/all.css')")
                js("require('./theme.css')")
                true
            }
        const val SWITCH = "#lapis-encounter-map-minimap-switch"
    }

    // ── the picture itself (injected frame and clock) ────────────────────

    private val template = EncounterMapTemplates.of(EncounterRoomLayout.HALL, false)!!

    private fun person(
        id: String,
        x: Int,
        y: Int,
    ) = EncounterMapPositionDto(id, x, y, EncounterMapFacing.NORTH, "ZZ")

    private fun model(
        vararg people: EncounterMapPositionDto,
        status: String = "Reihe 8, Spalte 6 · Eine Person in Ihrer Nähe",
    ) = EncounterMapModel(
        template = template,
        people = people.toList(),
        selfId = "me",
        selfOnMap = true,
        canWalk = true,
        status = status,
        near = listOf("Berta Beispiel"),
        nearMore = 0,
    )

    private class Frames {
        var clock = 10_000.0
        val queue = mutableListOf<(Double) -> Unit>()

        fun raf(callback: (Double) -> Unit) {
            queue += callback
        }

        /** Runs the frames that are queued right now (one animation frame). */
        fun runFrame() {
            val now = queue.toList()
            queue.clear()
            now.forEach { it(clock) }
        }
    }

    private suspend fun withMini(block: suspend (EncounterMiniMap, Frames, HTMLElement, () -> Int) -> Unit) {
        assertTrue(stylesLoaded)
        val frames = Frames()
        var opened = 0
        mountedForm("encounter-minimap") { root, element ->
            val mini =
                EncounterMiniMap(
                    template = template,
                    describeId = "mini-describe",
                    onOpen = { opened++ },
                    raf = { callback -> frames.raf(callback) },
                    now = { frames.clock },
                )
            root.add(mini.button)
            root.add(mini.description)
            try {
                block(mini, frames, element()) { opened }
            } finally {
                mini.dispose()
            }
        }
    }

    @Test
    fun manyRendersInAShortTime_makeOnePaint_andAPaintWithinTheGap_waitsForTheNextFrame(): Promise<Unit> =
        formTest {
            withMini { mini, frames, _, _ ->
                mini.render(model(person("me", 5, 7)))
                mini.render(model(person("me", 5, 6)))
                mini.render(model(person("me", 5, 5)))
                assertEquals(1, frames.queue.size, "ONE animation frame is asked for, however often render is called")
                assertEquals(0, mini.paints)
                frames.runFrame()
                assertEquals(1, mini.paints, "the latest model was painted once")
                // 100 ms later: the frame comes, but the gap of 250 ms is not over: no paint, the frame is asked for again
                frames.clock += 100
                mini.render(model(person("me", 5, 4)))
                frames.runFrame()
                assertEquals(1, mini.paints)
                assertEquals(1, frames.queue.size, "the next frame is already queued")
                frames.clock += 100
                frames.runFrame()
                assertEquals(1, mini.paints)
                frames.clock += 100
                frames.runFrame()
                assertEquals(2, mini.paints, "the gap is over: painted")
                assertTrue(frames.queue.isEmpty(), "nothing is queued once the picture is current")
                // a render after a long pause paints at once (in the next frame)
                frames.clock += 5_000
                mini.render(model(person("me", 5, 3)))
                frames.runFrame()
                assertEquals(3, mini.paints)
            }
        }

    @Test
    fun aDisposedOverview_paintsNothingMore(): Promise<Unit> =
        formTest {
            withMini { mini, frames, _, _ ->
                mini.render(model(person("me", 5, 7)))
                mini.dispose()
                frames.runFrame()
                assertEquals(0, mini.paints)
                mini.render(model(person("me", 5, 6)))
                assertTrue(frames.queue.isEmpty())
            }
        }

    @Test
    fun theOwnFigureIsMarked_theOthersCarryNothing_andFiguresOfPeopleWhoLeftAreRemoved(): Promise<Unit> =
        formTest {
            withMini { mini, frames, element, _ ->
                mini.render(model(person("me", 5, 7), person("c2", 3, 3), person("c3", 8, 6)))
                frames.runFrame()
                awaitUntil("three figures") { element.allOf(".lapis-encounter-minimap__figure").size == 3 }
                val figures = element.allOf(".lapis-encounter-minimap__figure")
                assertEquals(1, figures.count { it.classList.contains("is-self") }, "exactly one own figure")
                val self = figures.first { it.classList.contains("is-self") }
                assertTrue(self.getAttribute("style").orEmpty().contains("--x: 5"), self.getAttribute("style"))
                assertTrue(self.getAttribute("style").orEmpty().contains("--y: 7"))
                // 96 tiles, all hidden from assistive technology
                val tiles = element.allOf(".lapis-encounter-minimap__tile")
                assertEquals(96, tiles.size)
                assertTrue(tiles.all { it.getAttribute("aria-hidden") == "true" })
                // no name, no initials, no data attribute, no title anywhere in the button
                val button = element.querySelector(".lapis-encounter-minimap") as HTMLElement
                assertEquals("", button.textContent.orEmpty().trim(), "the picture carries no text (no initials, no name)")
                val all = listOf(button) + button.allOf("*")
                assertTrue(all.none { it.hasAttribute("title") })
                assertTrue(
                    all.none { el ->
                        (0 until el.attributes.length).any {
                            el.attributes
                                .item(it)!!
                                .name
                                .startsWith("data-")
                        }
                    },
                    "no data attribute",
                )
                assertTrue(all.none { it.outerHTML.contains("ZZ") || it.outerHTML.contains("Berta") })
                // c2 leaves, c3 moves
                mini.render(model(person("me", 5, 6), person("c3", 8, 5)))
                frames.clock += 300
                frames.runFrame()
                awaitUntil("two figures") { element.allOf(".lapis-encounter-minimap__figure").size == 2 }
                val after = element.allOf(".lapis-encounter-minimap__figure")
                assertEquals(1, after.count { it.classList.contains("is-self") })
                assertTrue(after.any { it.getAttribute("style").orEmpty().contains("--y: 5") })
                // the same figure element is moved, not rebuilt
                assertTrue(after.any { a -> figures.any { it === a } })
            }
        }

    @Test
    fun theButton_hasAFixedName_andIsDescribedByTheStatusSentenceWithoutNames(): Promise<Unit> =
        formTest {
            withMini { mini, frames, element, _ ->
                mini.render(model(person("me", 5, 7)))
                frames.runFrame()
                val button = element.querySelector(".lapis-encounter-minimap") as HTMLElement
                assertEquals("Karte öffnen", button.getAttribute("aria-label"))
                assertEquals("mini-describe", button.getAttribute("aria-describedby"))
                awaitUntil("the sentence") {
                    element.querySelector("#mini-describe")?.textContent ==
                        "Reihe 8, Spalte 6 · Eine Person in Ihrer Nähe"
                }
                assertFalse(
                    element
                        .querySelector("#mini-describe")!!
                        .textContent
                        .orEmpty()
                        .contains("Berta"),
                )
            }
        }

    @Test
    fun aTap_callsOnOpen(): Promise<Unit> =
        formTest {
            withMini { _, _, element, opened ->
                (element.querySelector(".lapis-encounter-minimap") as HTMLElement).click()
                assertEquals(1, opened())
            }
        }

    // ── the order of the overflow ────────────────────────────────────────

    @Test
    fun theOverviewLeavesTheBarFirst_andIsOnlyInTheOrderForARoomWithAMap(): Promise<Unit> =
        formTest {
            val withMini = encounterOverflowOrder(emptySet(), map = true, miniMap = true)
            assertEquals(EncounterControlSlot.MiniMap, withMini.first())
            assertEquals(1, withMini.count { it == EncounterControlSlot.MiniMap })
            assertEquals(EncounterControlSlot.Fullscreen, withMini[1])
            assertTrue(EncounterControlSlot.MiniMap !in encounterOverflowOrder(emptySet(), map = true))
            assertTrue(EncounterControlSlot.MiniMap !in encounterOverflowOrder(emptySet()))
        }

    // ── in the real room ─────────────────────────────────────────────────

    private val mapSpace = testSpace(profile = EncounterProfile.ASSEMBLY, roomLayout = EncounterRoomLayout.HALL, mapEnabled = true)
    private val clock = 1_000_000.0
    private val me = testPerson("me", name = "Ich Selbst")
    private val berta = testPerson("c2", name = "Berta Beispiel")

    private suspend fun withMapRoom(
        guest: Boolean = false,
        space: network.lapis.cloud.shared.domain.EncounterSpaceDto = mapSpace,
        block: suspend (EncounterRoomRig, HTMLElement) -> Unit,
    ) {
        assertTrue(stylesLoaded)
        val snapshot = routeOf { rpcService<IEncounterSpaceService>().mapSnapshot("space-1") }
        withEncounterRoom(
            entry = testEntry(),
            peopleOf = { listOf(testPerson("me", name = "Ich Selbst", isGuest = guest), berta) },
            clock = { clock },
            space = space,
            extraRespond = { request ->
                if (request.rpcRoute == snapshot) {
                    request.answerWith(
                        jsonOf(
                            EncounterMapSnapshotDto.serializer(),
                            EncounterMapSnapshotDto(
                                "aa",
                                1,
                                listOf(EncounterMapPositionDto("me", 5, 7, EncounterMapFacing.NORTH, "IS"), person("c2", 3, 3)),
                                EncounterMapSelfDto(onMap = true, x = 5, y = 7),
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

    private fun HTMLElement.q(selector: String): HTMLElement = assertNotNull(querySelector(selector) as? HTMLElement, "no $selector")

    @Test
    fun theOverviewIsShownExactlyWhileTheSwitchIsOn_theScreenIsWide_andTheLayerIsClosed(): Promise<Unit> =
        formTest {
            withMapRoom { rig, element ->
                awaitUntil("the map button") { element.querySelector(".lapis-encounter-map-open") != null }
                rig.room.narrowQuery = { false }
                val mini = assertNotNull(rig.room.miniMapView, "a member of a room with a map has the overview")
                val overlay = assertNotNull(rig.room.mapOverlayView)
                assertFalse(mini.button.visible, "hidden until the switch is on")
                // open the layer and switch the overview on: still hidden, the layer shows the same picture
                element.q(".lapis-encounter-map-open").click()
                awaitUntil("the layer is open") { overlay.isOpen }
                val toggle = element.q(SWITCH)
                assertFalse((toggle.asDynamic().checked as Boolean), "off by default")
                toggle.click()
                assertTrue((toggle.asDynamic().checked as Boolean))
                assertFalse(mini.button.visible, "not while the layer is open")
                // closing the layer shows it
                overlay.close(returnFocus = false)
                awaitUntil("the layer is closed") { !overlay.isOpen }
                assertTrue(mini.button.visible, "switch on, wide screen, layer closed")
                // a narrow screen hides it, a wide one brings it back
                rig.room.narrowQuery = { true }
                rig.room.refreshMiniMapVisibility()
                assertFalse(mini.button.visible, "never on a narrow screen")
                rig.room.narrowQuery = { false }
                rig.room.refreshMiniMapVisibility()
                assertTrue(mini.button.visible)
                // opening the layer again hides it again
                element.q(".lapis-encounter-map-open").click()
                awaitUntil("the layer is open again") { overlay.isOpen }
                assertFalse(mini.button.visible)
                // switching it off (layer open) keeps it hidden after the close
                element.q(SWITCH).click()
                overlay.close(returnFocus = false)
                awaitUntil("closed again") { !overlay.isOpen }
                assertFalse(mini.button.visible, "the switch is off")
            }
        }

    @Test
    fun aTapOnTheOverview_opensTheMapLayer(): Promise<Unit> =
        formTest {
            withMapRoom { rig, element ->
                awaitUntil("the map button") { element.querySelector(".lapis-encounter-map-open") != null }
                rig.room.narrowQuery = { false }
                val overlay = assertNotNull(rig.room.mapOverlayView)
                element.q(".lapis-encounter-map-open").click()
                awaitUntil("the layer is open") { overlay.isOpen }
                element.q(SWITCH).click()
                overlay.close(returnFocus = false)
                awaitUntil("closed") { !overlay.isOpen }
                val mini = assertNotNull(rig.room.miniMapView)
                assertTrue(mini.button.visible)
                awaitUntil("the overview button is in the document") { element.querySelector(".lapis-encounter-minimap") != null }
                element.q(".lapis-encounter-minimap").click()
                awaitUntil("the tap opened the layer") { overlay.isOpen }
                assertFalse(mini.button.visible, "and the overview gives way to it")
            }
        }

    @Test
    fun theOverviewInTheRoom_showsTheFiguresOfTheMap_withoutAnyName(): Promise<Unit> =
        formTest {
            withMapRoom { rig, element ->
                awaitUntil("the map button") { element.querySelector(".lapis-encounter-map-open") != null }
                rig.room.narrowQuery = { false }
                val overlay = assertNotNull(rig.room.mapOverlayView)
                // the overview is only rendered into the document while it is shown: switch it on first
                element.q(".lapis-encounter-map-open").click()
                awaitUntil("the layer is open") { overlay.isOpen }
                element.q(SWITCH).click()
                overlay.close(returnFocus = false)
                awaitUntil("closed") { !overlay.isOpen }
                awaitUntil("two figures on the overview") { element.allOf(".lapis-encounter-minimap__figure").size == 2 }
                awaitUntil("one is the own") { element.allOf(".lapis-encounter-minimap__figure.is-self").size == 1 }
                val button = element.q(".lapis-encounter-minimap")
                assertFalse(button.outerHTML.contains("Berta"))
                assertFalse(button.outerHTML.contains("Ich Selbst"))
                assertEquals("lapis-encounter-minimap-description", button.getAttribute("aria-describedby"))
            }
        }

    @Test
    fun aGuest_hasNeitherTheOverviewNorItsSwitch(): Promise<Unit> =
        formTest {
            withMapRoom(guest = true) { rig, element ->
                delay(300)
                assertNull(rig.room.miniMapView)
                assertNull(element.querySelector(".lapis-encounter-minimap"))
                assertNull(element.querySelector(SWITCH))
                assertNull(element.querySelector("#lapis-encounter-minimap-description"))
            }
        }

    @Test
    fun aRoomWithoutAMap_hasNoOverview(): Promise<Unit> =
        formTest {
            withMapRoom(space = testSpace(profile = EncounterProfile.ASSEMBLY)) { rig, element ->
                delay(300)
                assertNull(rig.room.miniMapView)
                assertNull(element.querySelector(".lapis-encounter-minimap"))
                assertNull(element.querySelector(SWITCH))
            }
        }
}
