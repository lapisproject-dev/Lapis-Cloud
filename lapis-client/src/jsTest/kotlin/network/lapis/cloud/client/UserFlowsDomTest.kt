package network.lapis.cloud.client

import io.kvision.html.ButtonStyle
import kotlinx.browser.window
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.MeetingPreparationNotesDto
import network.lapis.cloud.shared.domain.PreparationNoteSaveResultDto
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.FormRefusalCode
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.FormRefusalField
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.397 "User flows": form refusals, the pending route after a login, unsaved preparation notes. */
class UserFlowsDomTest {
    private val id = "0b7e2f10-1111-4222-8333-444455556666"

    private fun hash(value: String) {
        window.history.replaceState(null, "", value)
    }

    private fun cleanUp() {
        PendingRoute.clear()
        hash("#/")
    }

    // ---- refusal texts ----------------------------------------------------------------------------------------------------

    @Test
    fun refusalText_hasASentenceForEveryCode_andUnknownNamesParseToNull() {
        FormRefusalCode.entries.forEach { assertTrue(refusalText(it).isNotBlank(), it.name) }
        assertNull(parseRefusal(FormRefusalException(code = "SOMETHING_NEW")))
        assertEquals(
            FormRefusalCode.NEXT_MEETING_NOT_AFTER to FormRefusalField.NEXT_MEETING,
            parseRefusal(FormRefusalException(code = "NEXT_MEETING_NOT_AFTER", field = "NEXT_MEETING")),
        )
    }

    @Test
    fun submitRefusable_withAField_marksAndFocusesIt_andLeavesTheAlertEmpty(): Promise<Unit> =
        formTest {
            mountedForm("refusable-field") { root, element ->
                val form = root.lapisForm()
                val field = form.textField(label = "Titel")
                val button = newActionButton(ActionIcon.SAVE, "Speichern", ButtonStyle.PRIMARY)
                form.buttons(primary = button)
                awaitUntil("the input") { element().querySelector("input") != null }
                form.submitRefusable(button = button, fieldFor = { field }) {
                    throw FormRefusalException(code = "NEXT_MEETING_NOT_AFTER", field = "NEXT_MEETING")
                }
                val input = element().querySelector("input") as HTMLElement
                awaitUntil("marked") { input.getAttribute("aria-invalid") == "true" }
                val describedBy = assertNotNull(input.getAttribute("aria-describedby"))
                assertTrue(
                    describedBy.split(" ").any {
                        element()
                            .querySelector("#$it")
                            ?.textContent
                            .orEmpty()
                            .contains("nach dieser Sitzung")
                    },
                    "the sentence is linked to the field",
                )
                awaitUntil("focus") { kotlinx.browser.document.activeElement === input }
                assertEquals(
                    "",
                    element()
                        .querySelector("[role=alert]")
                        ?.textContent
                        .orEmpty()
                        .trim(),
                )
            }
        }

    @Test
    fun submitRefusable_withoutAField_usesTheAlert_andAnUnknownCodeDoesNot(): Promise<Unit> =
        formTest {
            mountedForm("refusable-alert") { root, element ->
                val form = root.lapisForm()
                val button = newActionButton(ActionIcon.SAVE, "Speichern", ButtonStyle.PRIMARY)
                form.buttons(primary = button)
                awaitUntil("the alert") { element().querySelector("[role=alert]") != null }

                fun alert() =
                    element()
                        .querySelector("[role=alert]")
                        ?.textContent
                        .orEmpty()
                        .trim()
                form.submitRefusable(button = button, fieldFor = { null }) {
                    throw FormRefusalException(code = "VOTE_ALREADY_EXISTS")
                }
                awaitUntil("the alert text") { alert().contains("Abstimmung") }
                form.submitRefusable(button = button, fieldFor = { null }) {
                    throw FormRefusalException(code = "SOMETHING_NEW")
                }
                awaitUntil("cleared again, nothing invented") { alert().isEmpty() }
            }
        }

    // ---- pending route ----------------------------------------------------------------------------------------------------

    @Test
    fun pendingRoute_parsesOnlyTheAllowedPages() {
        assertEquals(PendingRoute.Kind.MEETING to id, PendingRoute.parse("#/meetings/$id"))
        assertEquals(PendingRoute.Kind.MEETING to id, PendingRoute.parse("#/meetings/${id.uppercase()}"))
        assertEquals(PendingRoute.Kind.ENCOUNTER to id, PendingRoute.parse("#/begegnung/$id"))
        assertEquals(PendingRoute.Kind.MOTIONS to "", PendingRoute.parse("#/motions"))
        listOf(
            "#/events",
            "#/begegnung",
            "#/members/$id",
            "#/meetings/$id?x=1",
            "#/meetings/$id#frag",
            "#//evil.example/meetings",
            "https://evil.example/#/meetings/$id",
            "javascript:alert(1)",
            "#/meetings/not-a-uuid",
            "#/meetings/" + "z".repeat(36),
        ).forEach { assertNull(PendingRoute.parse(it), it) }
    }

    @Test
    fun pendingRoute_isTakenOnce_byItsOwner_andNotWhenExpiredOrForeign() {
        cleanUp()
        PendingRoute.remember(PendingRoute.Kind.MEETING, id, "member-a")
        assertNull(PendingRoute.take("member-b"), "another account")
        assertNull(PendingRoute.take("member-a"), "consumed by the first read")

        PendingRoute.remember(PendingRoute.Kind.MOTION, id)
        assertEquals("/motions/$id", PendingRoute.take("member-b")?.route)
        assertNull(PendingRoute.take("member-b"), "read once")

        window.sessionStorage.setItem(PendingRoute.KEY, "MEETING|$id||${Date.now() - PendingRoute.MAX_AGE_MS - 1000}")
        assertNull(PendingRoute.take("member-a"), "expired")
        window.sessionStorage.setItem(PendingRoute.KEY, "MEETING|javascript:alert(1)||${Date.now()}")
        assertNull(PendingRoute.take("member-a"), "a forged id")
        cleanUp()
    }

    @Test
    fun pendingRoute_isDroppedOnSignOut_butKeptOnSignIn() {
        cleanUp()
        AppState.setSession(null)
        PendingRoute.remember(PendingRoute.Kind.TENDER, id)
        AppState.setSession(uiSession("member-a"))
        assertEquals(PendingRoute.Kind.TENDER, PendingRoute.peekKind(), "a sign-in keeps it")
        AppState.setSession(null)
        assertNull(PendingRoute.peekKind(), "a sign-out drops it")
        cleanUp()
    }

    @Test
    fun continueAfterLogin_goesToThePendingPage_elseToTheDashboard() {
        cleanUp()
        val visited = mutableListOf<String>()
        PendingRoute.remember(PendingRoute.Kind.EVENT, id, "member-a")
        continueAfterLogin("member-a", dashboard = { visited += "dashboard" }, navigate = { visited += it })
        continueAfterLogin("member-a", dashboard = { visited += "dashboard" }, navigate = { visited += it })
        assertEquals(listOf("/events/$id", "dashboard"), visited)
        cleanUp()
    }

    private fun uiSession(memberId: String) =
        network.lapis.cloud.shared.domain.SessionInfoDto(
            memberId = memberId,
            displayName = "Vera",
            role = network.lapis.cloud.shared.domain.AccountRole.MEMBER,
            expiresAt = LocalDateTime(2099, 1, 1, 0, 0),
        )

    // ---- preparation notes ------------------------------------------------------------------------------------------------

    private fun noteRpc(list: suspend (String) -> MeetingPreparationNotesDto) =
        PreparationNoteRpc(list = list, save = { _, _, version, _ -> PreparationNoteSaveResultDto(true, version + 1) })

    @Test
    fun preparationNote_showsUnsavedAlsoCollapsed_andTheMeetingKnowsIt(): Promise<Unit> =
        formTest {
            PreparationNoteDrafts.clear()
            mountedForm("prep-dirty") { root, element ->
                renderPreparationNote(root, "m1", "a1", null, true, noteRpc { MeetingPreparationNotesDto(it, true, emptyList()) })
                awaitUntil("the field") { element().querySelector("textarea") != null }
                assertTrue(!PreparationNoteDrafts.anyDirty("m1"))
                val area = element().querySelector("textarea") as HTMLTextAreaElement
                area.value = "Entwurf"
                area.dispatchEvent(Event("input"))
                awaitUntil("the marker") {
                    element()
                        .querySelector("summary")
                        ?.textContent
                        .orEmpty()
                        .contains("Ungespeichert")
                }
                assertTrue(PreparationNoteDrafts.anyDirty("m1"))
                element().buttonNamed("Notiz speichern").click()
                awaitUntil("saved") { !PreparationNoteDrafts.anyDirty("m1") }
                awaitUntil("the marker is gone") {
                    !element()
                        .querySelector("summary")
                        ?.textContent
                        .orEmpty()
                        .contains("Ungespeichert")
                }
            }
            PreparationNoteDrafts.clear()
        }

    @Test
    fun preparationNotes_loadError_offersARetry_andARefusalStaysSilent(): Promise<Unit> =
        formTest {
            var failures = 1
            mountedForm("prep-error") { root, element ->
                val view =
                    PreparationNotesView(
                        "m1",
                        noteRpc {
                            if (failures-- > 0) throw IllegalStateException("boom")
                            MeetingPreparationNotesDto(it, true, emptyList())
                        },
                    )
                view.attach(root, "a1")
                view.load()
                element().awaitButton("Erneut versuchen").click()
                awaitUntil("the note after the retry") { element().querySelector("textarea") != null }
                assertTrue(!element().textContent.orEmpty().contains("nicht geladen"))
            }
            mountedForm("prep-forbidden") { root, element ->
                val view = PreparationNotesView("m1", noteRpc { throw ForbiddenException() })
                view.attach(root, "a1")
                view.load()
                delay(100)
                assertTrue(element().querySelector("button") == null)
                assertEquals("", element().textContent.orEmpty().trim())
            }
        }

    /** Never dispatches a real `beforeunload` (Karma treats it as a page reload): the registered listeners are counted and left alone. */
    @Test
    fun leaveGuard_registersOneListener_andRemovesItWithThePage(): Promise<Unit> =
        formTest {
            withBeforeUnloadSpy { active ->
                mountedForm("leave-guard") { root, element ->
                    root.leaveGuard { true }
                    awaitUntil("registered") { active() == 1 }
                    assertNotNull(element())
                }
                awaitUntil("removed with the page") { active() == 0 }
            }
        }
}
