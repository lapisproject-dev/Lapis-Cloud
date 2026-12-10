package network.lapis.cloud.client.encounter

import io.kvision.html.div
import kotlinx.browser.document
import kotlinx.browser.window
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
import network.lapis.cloud.shared.domain.EncounterMapMove
import network.lapis.cloud.shared.domain.EncounterMapPositionDto
import network.lapis.cloud.shared.domain.EncounterMapSelfDto
import network.lapis.cloud.shared.domain.EncounterMapSnapshotDto
import network.lapis.cloud.shared.domain.EncounterMapTemplate
import network.lapis.cloud.shared.domain.EncounterMapTemplates
import network.lapis.cloud.shared.domain.EncounterProfile
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * V1.9.359 -- the table jump targets of the map view (entries, letters on the tiles, the click), the repeated status line of a jump (the live region
 * must really see a change), and the press-and-hold of the arrow pad (it steps, it ends on every way out).
 */
class EncounterMapJumpAndPadDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('zzz-kvision-assets/css/kv-style.css')")
                js("require('./theme.css')")
                true
            }

        /** One step of the held pad: the controller's gap plus the view's margin (see `startHold`). */
        const val HOLD_PERIOD_MS = 160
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
            calls +=
                when (target) {
                    is EncounterMapJumpTarget.Anchor -> "teleport:${target.anchor.name}"
                    is EncounterMapJumpTarget.Table -> "table:${target.index}"
                }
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

        val steps: Int get() = calls.count { it.startsWith("step:") }
    }

    private fun model(
        template: EncounterMapTemplate,
        notice: EncounterMapJumpNotice? = null,
        seq: Int = 0,
        speak: Boolean = false,
    ) = EncounterMapModel(
        template = template,
        people = listOf(EncounterMapPositionDto("me", 5, 7, EncounterMapFacing.NORTH, "AB")),
        selfId = "me",
        selfOnMap = true,
        canWalk = true,
        status = "Reihe 8, Spalte 6",
        near = emptyList(),
        nearMore = 0,
        jumpNotice = notice,
        jumpNoticeSeq = seq,
        jumpNoticeSpeak = speak,
    )

    private suspend fun withView(
        template: EncounterMapTemplate,
        block: suspend (EncounterMapView, Handler, HTMLElement) -> Unit,
    ) {
        assertTrue(stylesLoaded)
        mountedForm("encounter-map-jump") { root, element ->
            val wrapper = root.div(className = "lapis-encounter-room lapis-encounter")
            val handler = Handler()
            var view: EncounterMapView? = null
            val overlay =
                EncounterMapOverlay(
                    parent = wrapper,
                    notice = null,
                    canWalk = true,
                    focusInitial = { view?.focusBoard() },
                    onOpened = {},
                    onClosed = {},
                )
            view =
                EncounterMapView(
                    host = overlay.host,
                    terms = termsFor(EncounterProfile.ASSEMBLY),
                    template = template,
                    handler = handler,
                    canWalk = true,
                )
            overlay.open()
            try {
                block(view, handler, element())
            } finally {
                overlay.dispose()
            }
        }
    }

    private val theatre = EncounterMapTemplates.of(EncounterRoomLayout.HALL, true)!!
    private val smallGroup = EncounterMapTemplates.of(EncounterRoomLayout.SMALL_GROUP, false)!!

    private fun HTMLElement.entries(): List<HTMLElement> = allOf(".lapis-encounter-map__jump-item")

    // ── the table targets ────────────────────────────────────────────────

    @Test
    fun theTheatreHall_listsFourStandingTables_withLettersOnTheirTiles_andAClickJumpsToTheTableIndex(): Promise<Unit> =
        formTest {
            withView(theatre) { view, handler, element ->
                view.render(model(theatre))
                awaitUntil("the entries") { element.entries().size == 7 }
                assertEquals(
                    listOf("Eingang", "Podium", "Mitte", "Stehtisch A", "Stehtisch B", "Stehtisch C", "Stehtisch D"),
                    element.entries().map { it.textContent.orEmpty().trim() },
                )
                // the letters sit on exactly the label tiles of the template, as aria-hidden literals
                val letters = element.allOf(".lapis-encounter-map__table-letter")
                assertEquals(listOf("A", "B", "C", "D"), letters.map { it.textContent.orEmpty().trim() })
                assertTrue(letters.all { it.getAttribute("aria-hidden") == "true" })
                assertEquals(
                    theatre.tableLabelTiles.map { it.toString() },
                    letters.map { it.parentElement!!.getAttribute("data-cell").orEmpty() },
                )
                element.entries().first { it.textContent.orEmpty().trim() == "Stehtisch C" }.click()
                assertEquals(listOf("table:2"), handler.calls)
                element.entries().first { it.textContent.orEmpty().trim() == "Stehtisch A" }.click()
                assertEquals("table:0", handler.calls.last())
                // an anchor is still an anchor, never a table
                element.entries().first { it.textContent.orEmpty().trim() == "Mitte" }.click()
                assertEquals("teleport:CENTER", handler.calls.last())
            }
        }

    @Test
    fun theSmallGroup_namesItsTables_Tafel_andThePlainHallHasNoTableEntries(): Promise<Unit> =
        formTest {
            withView(smallGroup) { view, handler, element ->
                view.render(model(smallGroup))
                awaitUntil("the entries") { element.entries().size == 5 }
                assertEquals(
                    listOf("Eingang", "Podium", "Mitte", "Tafel A", "Tafel B"),
                    element.entries().map { it.textContent.orEmpty().trim() },
                )
                element.entries().first { it.textContent.orEmpty().trim() == "Tafel B" }.click()
                assertEquals(listOf("table:1"), handler.calls)
            }
            val plain = EncounterMapTemplates.of(EncounterRoomLayout.HALL, false)!!
            withView(plain) { view, _, element ->
                view.render(model(plain))
                awaitUntil("the entries") { element.entries().size == 3 }
                assertTrue(element.allOf(".lapis-encounter-map__table-letter").isEmpty())
            }
        }

    // ── the status line of a repeated jump ───────────────────────────────

    /** Records the text of the notice after every batch of DOM mutations. */
    private fun observe(
        target: HTMLElement,
        log: MutableList<String>,
    ): dynamic {
        val callback: () -> Unit = { log += target.textContent.orEmpty() }
        val observer = js("new MutationObserver(callback)")
        observer.observe(target, js("({childList: true, characterData: true, subtree: true})"))
        return observer
    }

    @Test
    fun aRepeatedIdenticalNotice_isClearedInTheRealDom_beforeItIsSetAgain_soTheLiveRegionSeesAChange(): Promise<Unit> =
        formTest {
            withView(theatre) { view, _, element ->
                val terms = termsFor(EncounterProfile.ASSEMBLY)
                val arrived = EncounterMapJumpNotice.Arrived(EncounterMapJumpTarget.Table(0))
                val sentence = terms.mapArrived(theatre, EncounterMapJumpTarget.Table(0))
                view.render(model(theatre, arrived, seq = 1, speak = true))
                val notice = { element.querySelector(".lapis-encounter-map__jump-notice") as HTMLElement }
                awaitUntil("the first notice") { notice().textContent == sentence }
                val seen = mutableListOf<String>()
                val observer = observe(notice(), seen)
                // the same sentence again, to be spoken again
                view.render(model(theatre, arrived, seq = 2, speak = true))
                awaitUntil("the sentence is back") { seen.size >= 2 && notice().textContent == sentence }
                observer.disconnect()
                // the DOM text went through the empty line (in a patch of its own) and then through the sentence again
                val firstEmpty = seen.indexOf("")
                assertTrue(firstEmpty >= 0, "the line was emptied in the real DOM: $seen")
                assertTrue(seen.drop(firstEmpty + 1).contains(sentence), "and set again afterwards: $seen")
                assertEquals("polite", notice().getAttribute("aria-live"))
                assertEquals("status", notice().getAttribute("role"))
            }
        }

    @Test
    fun anUnchangedNoticeWithoutSpeak_leavesTheDomAlone_andALaterNoticeWinsOverAPendingRepeat(): Promise<Unit> =
        formTest {
            withView(theatre) { view, _, element ->
                val terms = termsFor(EncounterProfile.ASSEMBLY)
                val busy = EncounterMapJumpNotice.Busy
                val busyText = terms.mapJumpBusy()
                view.render(model(theatre, busy, seq = 1, speak = true))
                val notice = { element.querySelector(".lapis-encounter-map__jump-notice") as HTMLElement }
                awaitUntil("the busy line") { notice().textContent == busyText }
                val seen = mutableListOf<String>()
                val observer = observe(notice(), seen)
                // repainted, not spoken: no mutation of the text
                view.render(model(theatre, busy, seq = 2, speak = false))
                delay(200)
                assertEquals(emptyList(), seen, "a silent repeat leaves the text alone")
                // a repeat to be spoken, immediately followed by another sentence: the other sentence must not be overwritten by the old one
                view.render(model(theatre, busy, seq = 3, speak = true))
                val arrived =
                    EncounterMapJumpNotice.Arrived(
                        EncounterMapJumpTarget.Anchor(network.lapis.cloud.shared.domain.EncounterMapAnchor.CENTER),
                    )
                view.render(model(theatre, arrived, seq = 4, speak = true))
                val arrivedText =
                    terms.mapArrived(
                        theatre,
                        EncounterMapJumpTarget.Anchor(network.lapis.cloud.shared.domain.EncounterMapAnchor.CENTER),
                    )
                awaitUntil("the later sentence") { notice().textContent == arrivedText }
                delay(250)
                observer.disconnect()
                assertEquals(arrivedText, notice().textContent, "the pending repeat of the old sentence did not come back")
            }
        }

    // ── press and hold on the pad ────────────────────────────────────────

    private fun HTMLElement.padButton(area: String): HTMLElement = querySelector(".lapis-encounter-map__pad-button--$area") as HTMLElement

    private fun pointer(
        target: HTMLElement,
        type: String,
    ) {
        val event = js("new PointerEvent(type, {bubbles: true, cancelable: true, isPrimary: true, button: 0, pointerId: 41})")
        target.dispatchEvent(event.unsafeCast<org.w3c.dom.events.Event>())
    }

    private fun clickWithDetail(
        target: HTMLElement,
        detail: Int,
    ) {
        val event = js("new MouseEvent('click', {bubbles: true, cancelable: true, detail: detail})")
        target.dispatchEvent(event.unsafeCast<org.w3c.dom.events.Event>())
    }

    /** Presses the up button, waits until it has stepped repeatedly, ends the hold with [stop], and checks that it really stops. */
    private suspend fun assertHoldEndsWith(stop: (EncounterMapView, HTMLElement) -> Unit) {
        withView(theatre) { view, handler, element ->
            view.render(model(theatre))
            val up = element.padButton("up")
            pointer(up, "pointerdown")
            assertEquals(1, handler.steps, "the press steps once at once")
            assertEquals("step:NORTH", handler.calls.last())
            awaitUntil("it keeps stepping while held") { handler.steps >= 3 }
            stop(view, element)
            val atStop = handler.steps
            delay(HOLD_PERIOD_MS * 3L)
            assertEquals(atStop, handler.steps, "no step after the hold ended")
        }
    }

    @Test
    fun aPress_stepsAtOnce_thenRepeats_andPointerUpEndsIt(): Promise<Unit> =
        formTest {
            assertHoldEndsWith {
                _,
                e,
                ->
                pointer(e.padButton("up"), "pointerup")
            }
        }

    @Test
    fun pointerCancel_endsTheHold(): Promise<Unit> = formTest { assertHoldEndsWith { _, e -> pointer(e.padButton("up"), "pointercancel") } }

    @Test
    fun aLostPointerCapture_endsTheHold(): Promise<Unit> =
        formTest {
            assertHoldEndsWith {
                _,
                e,
                ->
                pointer(e.padButton("up"), "lostpointercapture")
            }
        }

    @Test
    fun theWindowLosingFocus_endsTheHold(): Promise<Unit> =
        formTest {
            assertHoldEndsWith {
                _,
                _,
                ->
                window.dispatchEvent(
                    org.w3c.dom.events
                        .Event("blur"),
                )
            }
        }

    @Test
    fun aHiddenTab_endsTheHold(): Promise<Unit> =
        formTest {
            assertHoldEndsWith { _, _ ->
                js("Object.defineProperty(document, 'hidden', {configurable: true, get: function () { return true; }})")
                try {
                    document.dispatchEvent(
                        org.w3c.dom.events
                            .Event("visibilitychange"),
                    )
                } finally {
                    js("delete document.hidden")
                }
            }
        }

    @Test
    fun aVisibleTabChange_doesNotEndTheHold(): Promise<Unit> =
        formTest {
            withView(theatre) { view, handler, element ->
                view.render(model(theatre))
                pointer(element.padButton("left"), "pointerdown")
                awaitUntil("stepping") { handler.steps >= 2 }
                document.dispatchEvent(
                    org.w3c.dom.events
                        .Event("visibilitychange"),
                )
                val before = handler.steps
                awaitUntil("still stepping") { handler.steps > before }
                view.stopHold()
            }
        }

    @Test
    fun stopHold_asTheClosingLayerCallsIt_andDispose_bothEndTheHold(): Promise<Unit> =
        formTest {
            assertHoldEndsWith { view, _ -> view.stopHold() }
            assertHoldEndsWith { view, _ -> view.dispose() }
        }

    @Test
    fun theClickAfterAPointerPress_isIgnored_aKeyboardActivationStepsExactlyOnce(): Promise<Unit> =
        formTest {
            withView(theatre) { view, handler, element ->
                view.render(model(theatre))
                val right = element.padButton("right")
                // a mouse/touch click carries detail >= 1: the press already stepped
                clickWithDetail(right, 1)
                assertEquals(0, handler.steps)
                // Enter/Space on the focused button is a click with detail 0
                clickWithDetail(right, 0)
                assertEquals(listOf("step:EAST"), handler.calls)
                right.click()
                assertEquals(2, handler.steps)
            }
        }

    @Test
    fun aSecondaryButtonPress_doesNotStartAHold(): Promise<Unit> =
        formTest {
            withView(theatre) { view, handler, element ->
                view.render(model(theatre))
                val event =
                    js("new PointerEvent('pointerdown', {bubbles: true, cancelable: true, isPrimary: true, button: 2, pointerId: 7})")
                element.padButton("down").dispatchEvent(event.unsafeCast<org.w3c.dom.events.Event>())
                delay(HOLD_PERIOD_MS * 2L)
                assertEquals(0, handler.steps)
            }
        }

    @Test
    fun closingTheLayerInTheRoom_endsAHeldStep_noMoreStepRequestsBehindAClosedLayer(): Promise<Unit> =
        formTest {
            val space = testSpace(profile = EncounterProfile.ASSEMBLY, roomLayout = EncounterRoomLayout.HALL, mapEnabled = true)
            val snapshot = routeOf { rpcService<IEncounterSpaceService>().mapSnapshot("space-1") }
            val step = routeOf { rpcService<IEncounterSpaceService>().mapStep("space-1", EncounterMapFacing.NORTH) }
            withEncounterRoom(
                entry = testEntry(),
                peopleOf = { listOf(testPerson("me", name = "Ich Selbst")) },
                clock = { 1_000_000.0 },
                space = space,
                extraRespond = { request ->
                    when (request.rpcRoute) {
                        snapshot ->
                            request.answerWith(
                                jsonOf(
                                    EncounterMapSnapshotDto.serializer(),
                                    EncounterMapSnapshotDto(
                                        "aa",
                                        1,
                                        listOf(EncounterMapPositionDto("me", 5, 7, EncounterMapFacing.NORTH, "IS")),
                                        EncounterMapSelfDto(onMap = true, x = 5, y = 7),
                                    ),
                                ),
                            )
                        step ->
                            request.answerWith(
                                jsonOf(
                                    EncounterMapSelfDto.serializer(),
                                    EncounterMapSelfDto(onMap = true, x = 5, y = 7, move = EncounterMapMove.BLOCKED),
                                ),
                            )
                        else -> null
                    }
                },
            ) { rig, element ->
                awaitUntil("the map button") { element.querySelector(".lapis-encounter-map-open") != null }
                val overlay = rig.room.mapOverlayView!!
                (element.querySelector(".lapis-encounter-map-open") as HTMLElement).click()
                awaitUntil("the layer is open") { overlay.isOpen }
                awaitUntil("the controller knows the position") { rig.room.mapControllerView?.selfOnMap == true }
                val stepRequests = { rig.requests.count { it.isRpc && it.rpcRoute == step } }
                pointer(element.padButton("up"), "pointerdown")
                awaitUntil("steps are sent while held") { stepRequests() >= 2 }
                overlay.close(returnFocus = false)
                awaitUntil("the layer is closed") { !overlay.isOpen }
                delay(HOLD_PERIOD_MS * 2L)
                val atClose = stepRequests()
                delay(HOLD_PERIOD_MS * 4L)
                assertEquals(atClose, stepRequests(), "no step request after the layer closed")
            }
        }
}
