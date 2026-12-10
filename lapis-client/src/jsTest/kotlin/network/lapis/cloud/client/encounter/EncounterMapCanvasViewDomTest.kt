package network.lapis.cloud.client.encounter

import io.kvision.html.div
import kotlinx.browser.document
import kotlinx.browser.window
import network.lapis.cloud.client.allOf
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.client.mountedForm
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import org.w3c.dom.HTMLElement
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.KeyboardEventInit
import org.w3c.dom.events.MouseEvent
import org.w3c.dom.events.MouseEventInit
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * V1.9.360 -- the DOM board while the canvas picture is on: the input path is the SAME one (keys, click, focus), the tiles are only made
 * transparent, and the "Kartendarstellung" switch says what it does and why it may be off.
 */
class EncounterMapCanvasViewDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('zzz-kvision-assets/css/kv-style.css')")
                js("require('./theme.css')")
                true
            }
    }

    private class Handler : EncounterMapHandler {
        val calls = mutableListOf<String>()

        override fun step(dir: EncounterMapFacing) {
            calls += "step:${dir.name}"
        }

        override fun walkTo(index: Int) {
            calls += "walk:$index"
        }

        override fun jump(target: EncounterMapJumpTarget) {
            calls += "jump"
        }

        override fun enterMap() {
            calls += "enter"
        }

        override fun leaveMap() {
            calls += "leave"
        }

        override fun describeAloud() {
            calls += "describe"
        }

        override fun setRendering(choice: EncounterMapRenderingChoice) {
            calls += "rendering:${choice.name}"
        }
    }

    private val template = EncounterMapTemplates.of(EncounterRoomLayout.HALL, false)!!

    private fun model() =
        EncounterMapModel(
            template = template,
            people = listOf(EncounterMapPositionDto("me", 5, 7, EncounterMapFacing.NORTH, "AB")),
            selfId = "me",
            selfOnMap = true,
            canWalk = true,
            status = "Reihe 8, Spalte 6",
            near = emptyList(),
            nearMore = 0,
        )

    private suspend fun withView(block: suspend (EncounterMapView, Handler, HTMLElement) -> Unit) {
        mountedForm("encounter-map-canvas-view") { root, element ->
            val host = root.div(className = "lapis-encounter-room lapis-encounter")
            val handler = Handler()
            val view =
                EncounterMapView(
                    host = host,
                    terms = termsFor(EncounterProfile.ASSEMBLY),
                    template = template,
                    handler = handler,
                    canWalk = true,
                )
            try {
                block(view, handler, element())
            } finally {
                view.dispose()
            }
        }
    }

    private fun key(
        target: HTMLElement,
        name: String,
    ) {
        target.dispatchEvent(KeyboardEvent("keydown", KeyboardEventInit(key = name, bubbles = true, cancelable = true)))
    }

    private fun HTMLElement.grid() = querySelector(".lapis-encounter-map__grid") as HTMLElement

    private fun HTMLElement.displayButton() = querySelector(".lapis-encounter-map__display-button") as HTMLElement

    private fun script(
        element: HTMLElement,
        handler: Handler,
    ): List<String> {
        val board = element.grid()
        handler.calls.clear()
        listOf("ArrowUp", "ArrowLeft", "s", "D", "l", "L").forEach { key(board, it) }
        val tile = element.querySelector("[data-cell='30']") as HTMLElement
        tile.dispatchEvent(MouseEvent("click", MouseEventInit(bubbles = true, cancelable = true)))
        return handler.calls.toList()
    }

    @Test
    fun withTheCanvasOn_keysAndClicksReachTheHandlerExactlyAsBefore(): Promise<Unit> =
        formTest {
            withView { view, handler, element ->
                view.render(model())
                awaitUntil("tiles") { element.allOf(".lapis-encounter-map__tile").size == 96 }
                val plain = script(element, handler)
                assertEquals(
                    listOf("step:NORTH", "step:WEST", "step:SOUTH", "step:EAST", "describe", "describe", "walk:30"),
                    plain,
                )
                view.setCanvasActive(true)
                assertTrue(element.querySelector(".lapis-encounter-map")!!.classList.contains("lapis-encounter-map--graphic"))
                assertEquals(plain, script(element, handler), "one input path: the same calls with the canvas on")
                view.setCanvasActive(false)
                assertFalse(element.querySelector(".lapis-encounter-map")!!.classList.contains("lapis-encounter-map--graphic"))
            }
        }

    @Test
    fun withTheCanvasOn_theBoardStaysOneFocusableTabStop_andTheTilesStayInTheTree(): Promise<Unit> =
        formTest {
            withView { view, _, element ->
                view.render(model())
                awaitUntil("tiles") { element.allOf(".lapis-encounter-map__tile").size == 96 }
                view.setCanvasActive(true)
                val board = element.grid()
                assertEquals("0", board.getAttribute("tabindex"))
                assertEquals("group", board.getAttribute("role"))
                board.focus()
                assertTrue(document.activeElement === board, "the board can take the focus")
                assertEquals(1, element.allOf(".lapis-encounter-map__grid[tabindex]").size)
                assertEquals(96, element.allOf(".lapis-encounter-map__tile[data-cell]").size)
                // the tiles are only transparent (they still take the click), the DOM figure stays
                val tile = element.querySelector(".lapis-encounter-map__tile--floor") as HTMLElement
                assertEquals("rgba(0, 0, 0, 0)", window.getComputedStyle(tile).backgroundColor)
                assertNotNull(element.querySelector(".lapis-encounter-map__figure"))
                assertEquals("true", element.querySelector(".lapis-encounter-map__figure")!!.getAttribute("aria-hidden"))
            }
        }

    @Test
    fun theCanvasLiesBehindTheBoard_soTheFocusRingStaysVisible_andItTakesNoPointer(): Promise<Unit> =
        formTest {
            withView { view, _, element ->
                view.render(model())
                awaitUntil("tiles") { element.allOf(".lapis-encounter-map__tile").size == 96 }
                val board = view.boardElement!!
                val canvas = document.createElement("canvas") as HTMLElement
                canvas.className = "lapis-encounter-map__canvas"
                board.insertBefore(canvas, board.firstChild)
                val canvasStyle = window.getComputedStyle(canvas)
                val gridStyle = window.getComputedStyle(element.grid())
                assertEquals("none", canvasStyle.getPropertyValue("pointer-events"))
                assertEquals("absolute", canvasStyle.getPropertyValue("position"))
                assertTrue(
                    canvasStyle.getPropertyValue("z-index").toInt() < gridStyle.getPropertyValue("z-index").toInt(),
                    "the grid (and its focus outline) is above the canvas",
                )
                assertEquals("0", canvasStyle.getPropertyValue("opacity"), "faded in only once the section carries the canvas class")
            }
        }

    @Test
    fun theSwitch_isHiddenUntilAskedFor_thenSaysGraphicOrSimple_withAriaPressed(): Promise<Unit> =
        formTest {
            withView { view, handler, element ->
                view.render(model())
                awaitUntil("the board") { element.querySelector(".lapis-encounter-map__grid") != null }
                assertTrue(
                    element.querySelector(".lapis-encounter-map__display") == null ||
                        window.getComputedStyle(element.querySelector(".lapis-encounter-map__display")!!).display == "none",
                    "nothing on offer until the room asks for the switch",
                )
                view.setRenderingToggle(EncounterMapToggleState(visible = true, graphic = true))
                awaitUntil("the label") {
                    (element.querySelector(".lapis-encounter-map__display-button")?.textContent) ==
                        "Kartendarstellung: Grafisch"
                }
                val button = element.displayButton()
                assertEquals("true", button.getAttribute("aria-pressed"))
                assertEquals("false", button.getAttribute("aria-disabled"))
                assertEquals("button", button.getAttribute("type"))
                assertFalse(button.hasAttribute("disabled"), "never the native disabled")
                button.click()
                assertEquals(listOf("rendering:SIMPLE"), handler.calls)
                view.setRenderingToggle(EncounterMapToggleState(visible = true, graphic = false))
                awaitUntil("the simple label") { button.textContent == "Kartendarstellung: Einfach" }
                assertEquals("false", button.getAttribute("aria-pressed"))
                handler.calls.clear()
                button.click()
                assertEquals(listOf("rendering:GRAPHIC"), handler.calls)
                view.setRenderingToggle(EncounterMapToggleState(visible = false, graphic = false))
                awaitUntil("hidden again") {
                    element.querySelector(".lapis-encounter-map__display")?.let { window.getComputedStyle(it).display == "none" } ?: true
                }
            }
        }

    @Test
    fun anUnavailableSwitch_isAriaDisabled_saysWhy_andDoesNothing(): Promise<Unit> =
        formTest {
            withView { view, handler, element ->
                view.render(model())
                view.setRenderingToggle(
                    EncounterMapToggleState(visible = true, graphic = true, unavailable = EncounterMapUnavailableReason.DEVICE),
                )
                awaitUntil("disabled") {
                    element.querySelector(".lapis-encounter-map__display-button")?.getAttribute("aria-disabled") ==
                        "true"
                }
                val button = element.displayButton()
                assertEquals("Kartendarstellung: Einfach", button.textContent, "not pressed: the picture is the simple one")
                assertEquals("false", button.getAttribute("aria-pressed"))
                val hintId = button.getAttribute("aria-describedby")!!
                assertEquals("Grafische Karte auf diesem Gerät nicht verfügbar", document.getElementById(hintId)!!.textContent)
                button.click()
                assertTrue(handler.calls.isEmpty(), "a disabled switch does nothing")
                view.setRenderingToggle(
                    EncounterMapToggleState(visible = true, graphic = true, unavailable = EncounterMapUnavailableReason.MOTION),
                )
                awaitUntil("the motion text") {
                    document.getElementById(hintId)?.textContent == "Grafische Karte ist wegen reduzierter Bewegung aus"
                }
                view.setRenderingToggle(EncounterMapToggleState(visible = true, graphic = true))
                awaitUntil("enabled again") { button.getAttribute("aria-disabled") == "false" }
                assertEquals(null, button.getAttribute("aria-describedby"))
            }
        }
}
