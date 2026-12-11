package network.lapis.cloud.client.encounter

import kotlinx.coroutines.delay
import network.lapis.cloud.client.RecordedRequest
import network.lapis.cloud.client.StubResponse
import network.lapis.cloud.client.answerWith
import network.lapis.cloud.client.awaitUntil
import network.lapis.cloud.client.formTest
import network.lapis.cloud.client.jsonOf
import network.lapis.cloud.client.livekit.DisconnectCause
import network.lapis.cloud.client.livekit.TableCameraFailure
import network.lapis.cloud.client.routeOf
import network.lapis.cloud.client.rpcService
import network.lapis.cloud.shared.domain.EncounterTableTokenAnswer
import network.lapis.cloud.shared.domain.EncounterTableTokenDto
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * V1.9.365 -- the video bubble button of a table in a real mounted room: it exists only with a token that carries `camera`, a click reaches the
 * session, a refusal is told in words, a camera the SERVER muted is not shown as "on", and a rotation never brings the camera back by itself.
 */
class EncounterTableCameraDomTest {
    private companion object {
        val stylesLoaded: Boolean =
            run {
                js("require('bootstrap/dist/css/bootstrap.min.css')")
                js("require('zzz-kvision-assets/css/kv-style.css')")
                js("require('./theme.css')")
                true
            }
        const val CAMERA_ON = "Kamera ausschalten"
        const val CAMERA_OFF = "Kamera einschalten"
    }

    private var clock = 1_000_000.0
    private val crowd = seatedCrowd()

    private fun HTMLElement.shown(): Boolean = getBoundingClientRect().let { it.width > 0 && it.height > 0 }

    private fun HTMLElement.camera(): HTMLElement? = barButtons().firstOrNull { it.barName() == CAMERA_ON || it.barName() == CAMERA_OFF }

    private suspend fun withTable(
        token: EncounterTableTokenDto,
        opener: FakeTableOpener,
        next: () -> EncounterTableTokenDto? = { null },
        block: suspend (HTMLElement) -> Unit,
    ) {
        assertTrue(stylesLoaded)
        val joinRoute = routeOf { rpcService<IEncounterSpaceService>().joinTable("space-1", 0, 0) }
        val tokenRoute = routeOf { rpcService<IEncounterSpaceService>().tableToken("space-1") }
        withEncounterRoom(
            entry = testEntry(),
            peopleOf = { listOf(testPerson("me", name = "Ich Selbst")) + crowd },
            clock = { clock },
            space = tablesSpace(),
            tableSessionOpener = opener.opener,
            extraRespond = { request: RecordedRequest ->
                when (request.rpcRoute) {
                    joinRoute -> request.answerWith(jsonOf(EncounterTableTokenDto.serializer(), token))
                    tokenRoute ->
                        request.answerWith(jsonOf(EncounterTableTokenAnswer.serializer(), EncounterTableTokenAnswer(token = next())))
                    else -> StubResponse()
                }
            },
        ) { _, element ->
            awaitUntil("the tables are drawn") { element.querySelectorAll(".lapis-encounter-table").length == 3 }
            (element.querySelector(".lapis-encounter-table-seat[data-table=\"0\"][data-table-seat=\"0\"]") as HTMLElement).click()
            awaitUntil("seated") { opener.opened.size == 1 && element.barControl("Mikrofon am Tisch").shown() }
            block(element)
        }
    }

    private fun HTMLElement.pressed(): Boolean = camera()?.getAttribute("aria-pressed") == "true"

    @Test
    fun aTokenWithoutCamera_hasNoCameraButton(): Promise<Unit> =
        formTest {
            val opener = FakeTableOpener()
            withTable(token = testTableToken(canPublishCamera = false), opener = opener) { element ->
                val button = element.camera()
                assertTrue(button == null || !button.shown(), "no camera button without the camera right")
                assertEquals(
                    emptyList(),
                    opener.opened
                        .single()
                        .second.cameraCalls,
                )
            }
        }

    @Test
    fun aClick_switchesTheCameraThroughTheSession_andOffAgain(): Promise<Unit> =
        formTest {
            val opener = FakeTableOpener()
            withTable(token = testTableToken(canPublishCamera = true), opener = opener) { element ->
                awaitUntil("the camera button is shown") { element.camera()?.shown() == true }
                assertFalse(element.pressed(), "the camera starts off")
                val session = opener.opened.single().second
                assertEquals(emptyList(), session.cameraCalls, "connecting never starts a camera")
                element.camera()!!.click()
                awaitUntil("on") { session.cameraCalls == listOf(true) && element.pressed() }
                element.camera()!!.click()
                awaitUntil("off") { session.cameraCalls == listOf(true, false) && !element.pressed() }
            }
        }

    @Test
    fun aRefusedCamera_staysOff_andIsToldInWords(): Promise<Unit> =
        formTest {
            val opener =
                FakeTableOpener { token ->
                    FakeTableSession(canPublish = token.canPublish).also { it.cameraFailure = TableCameraFailure.PERMISSION_DENIED }
                }
            withTable(token = testTableToken(canPublishCamera = true), opener = opener) { element ->
                awaitUntil("the camera button is shown") { element.camera()?.shown() == true }
                element.camera()!!.click()
                awaitUntil("the failure is told") { element.textContent.orEmpty().contains("Bitte erlauben Sie den Kamerazugriff") }
                assertFalse(element.pressed())
            }
        }

    @Test
    fun aCameraTheServerMuted_isNotShownAsOn_andTheCaptureStops(): Promise<Unit> =
        formTest {
            val opener = FakeTableOpener()
            withTable(token = testTableToken(canPublishCamera = true), opener = opener) { element ->
                awaitUntil("the camera button is shown") { element.camera()?.shown() == true }
                val session = opener.opened.single().second
                element.camera()!!.click()
                awaitUntil("on") { element.pressed() }
                opener.lastCallbacks!!.onLocalCameraMuted()
                awaitUntil("off, with the reason") {
                    !element.pressed() && element.textContent.orEmpty().contains("kein ausreichend kleines Bild")
                }
                awaitUntil("the capture was stopped") { session.cameraCalls == listOf(true, false) }
                assertFalse(element.textContent.orEmpty().contains("Kamera an"), "the status line must not claim the camera is on")
            }
        }

    @Test
    fun aRotation_neverBringsTheCameraBack(): Promise<Unit> =
        formTest {
            val opener = FakeTableOpener()
            var nextToken: EncounterTableTokenDto? = null
            withTable(token = testTableToken(canPublishCamera = true), opener = opener, next = { nextToken }) { element ->
                awaitUntil("the camera button is shown") { element.camera()?.shown() == true }
                element.camera()!!.click()
                awaitUntil("on") { element.pressed() }
                nextToken = testTableToken(room = "lc-et-2", canPublishCamera = true)
                opener.lastCallbacks!!.onDisconnected(DisconnectCause.Other)
                awaitUntil("a second session") { opener.opened.size == 2 }
                delay(150)
                val second = opener.opened[1].second
                assertEquals(emptyList(), second.cameraCalls, "the new session starts without a camera")
                assertFalse(assertNotNull(element.camera()).getAttribute("aria-pressed") == "true")
            }
        }
}
