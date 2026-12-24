package network.lapis.cloud.client

import io.kvision.panel.Root
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.AgendaItemDto
import network.lapis.cloud.shared.domain.MeetingPreparationNoteDto
import network.lapis.cloud.shared.domain.MeetingPreparationNotesDto
import org.w3c.dom.HTMLDetailsElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * V1.9.387 -- the wiring of the preparation notes: the conference section (text only while open, nothing for a late answer), the agenda table
 * (no DOM node for anybody else, no empty read-only box) and the unsaved text across a re-render of the meeting detail.
 */
class MeetingPreparationNotesWiringDomTest {
    private val at = LocalDateTime(2030, 5, 4, 19, 30)
    private val secret = "GEHEIME-NOTIZ-ZU-PUNKT-A1"

    private class Counting {
        var lists = 0
        var gate: CompletableDeferred<Unit>? = null
    }

    private fun rpc(
        counting: Counting,
        notes: List<MeetingPreparationNoteDto>,
        writable: Boolean = false,
    ) = PreparationNoteRpc(
        list = {
            counting.lists++
            counting.gate?.await()
            MeetingPreparationNotesDto(it, writable, notes)
        },
    )

    private fun HTMLElement.text(): String = textContent.orEmpty().replace(Regex("\\s+"), " ").trim()

    private fun item(
        id: String,
        position: Int,
        title: String,
    ) = AgendaItemDto(id, "m1", position, title, null, null, null)

    private suspend fun toggle(
        details: HTMLDetailsElement,
        open: Boolean,
    ) {
        var seen = false
        details.addEventListener("toggle", { seen = true })
        details.open = open
        awaitUntil("toggle event") { seen }
    }

    private suspend fun <T> conference(
        counting: Counting,
        notes: List<MeetingPreparationNoteDto>,
        block: suspend (HTMLElement, HTMLDetailsElement) -> T,
    ): T =
        mountedForm("prep-conference") { root: Root, element ->
            renderConferencePreparationNotes(
                parent = root,
                meetingId = "m1",
                agenda = { listOf("a1" to "Haushalt", "a2" to "Verschiedenes") },
                rpc = rpc(counting, notes),
            )
            awaitUntil("section mounted") { element().querySelector("details.lapis-prep-note--conference") != null }
            block(element(), element().querySelector("details.lapis-prep-note--conference") as HTMLDetailsElement)
        }

    @Test
    fun aClosedConferenceSection_hasNoNoteText_andMakesNoCall(): Promise<Unit> =
        formTest {
            val counting = Counting()
            conference(counting, listOf(MeetingPreparationNoteDto("a1", secret, 1, at))) { el, details ->
                delay(200)
                assertFalse(details.open)
                assertEquals(0, counting.lists, "no RPC while closed")
                assertFalse(el.text().contains(secret))
                assertEquals(0, el.allOf("pre").size)
            }
        }

    @Test
    fun opening_readsOnce_andShowsOnlyItemsWithANote(): Promise<Unit> =
        formTest {
            val counting = Counting()
            conference(counting, listOf(MeetingPreparationNoteDto("a1", secret, 1, at))) { el, details ->
                toggle(details, true)
                awaitUntil("the note") { el.text().contains(secret) }
                assertEquals(1, counting.lists)
                assertEquals(1, el.allOf("pre.lapis-prep-note__readonly").size)
                assertTrue(el.text().contains("Haushalt"))
                assertFalse(el.text().contains("Verschiedenes"), "an item without a note is not listed")
                assertEquals(0, el.allOf("textarea").size, "read-only")
            }
        }

    @Test
    fun closing_clearsTheText(): Promise<Unit> =
        formTest {
            val counting = Counting()
            conference(counting, listOf(MeetingPreparationNoteDto("a1", secret, 1, at))) { el, details ->
                toggle(details, true)
                awaitUntil("the note") { el.text().contains(secret) }
                toggle(details, false)
                assertFalse(el.text().contains(secret), "removed on close")
                assertEquals(0, el.allOf("pre").size)
            }
        }

    @Test
    fun aLateAnswerAfterClosing_isDropped(): Promise<Unit> =
        formTest {
            val counting = Counting()
            val gate = CompletableDeferred<Unit>()
            counting.gate = gate
            conference(counting, listOf(MeetingPreparationNoteDto("a1", secret, 1, at))) { el, details ->
                toggle(details, true)
                awaitUntil("the read started") { counting.lists == 1 }
                toggle(details, false)
                gate.complete(Unit)
                delay(300)
                assertFalse(details.open)
                assertFalse(el.text().contains(secret), "a late answer paints nothing into a closed section")
                assertEquals(0, el.allOf("pre").size)
            }
        }

    @Test
    fun theAgendaTable_withoutAView_hasNoPreparationNode(): Promise<Unit> =
        formTest {
            mountedForm("prep-agenda-none") { root: Root, element ->
                renderAgendaTable(root, listOf(item("a1", 1, "Haushalt")), canManage = false, onChanged = {})
                awaitUntil("the table") { element().querySelector("table") != null }
                delay(100)
                assertEquals(0, element().allOf(".lapis-prep-note").size)
                assertEquals(0, element().allOf(".lapis-prep-note-host").size)
            }
        }

    @Test
    fun aReadOnlyView_rendersNothingForAnItemWithoutANote(): Promise<Unit> =
        formTest {
            val counting = Counting()
            mountedForm("prep-agenda-readonly") { root: Root, element ->
                val view =
                    PreparationNotesView(
                        "m1",
                        rpc(counting, listOf(MeetingPreparationNoteDto("a1", secret, 1, at)), writable = false),
                    )
                renderAgendaTable(
                    root,
                    listOf(item("a1", 1, "Haushalt"), item("a2", 2, "Verschiedenes")),
                    canManage = false,
                    onChanged = {},
                    prepNotes = view,
                )
                view.load()
                awaitUntil("the note of a1") { element().text().contains(secret) }
                assertEquals(1, element().allOf("details.lapis-prep-note").size, "only the item with a note, no empty box for a2")
                assertEquals(1, counting.lists)
            }
        }

    @Test
    fun aWritableView_offersAnEditorEvenWithoutANote(): Promise<Unit> =
        formTest {
            mountedForm("prep-agenda-writable") { root: Root, element ->
                val view = PreparationNotesView("m1", rpc(Counting(), emptyList(), writable = true))
                renderAgendaTable(root, listOf(item("a1", 1, "Haushalt")), canManage = true, onChanged = {}, prepNotes = view)
                view.load()
                awaitUntil("the editor") { element().allOf("details.lapis-prep-note textarea").size == 1 }
            }
        }

    @Test
    fun unsavedText_survivesARebuildOfTheMeetingDetail(): Promise<Unit> =
        formTest {
            PreparationNoteDrafts.clear()
            try {
                val note = MeetingPreparationNoteDto("a1", "gespeichert", 2, at)
                mountedForm("prep-agenda-draft-1") { root: Root, element ->
                    val view = PreparationNotesView("m1", rpc(Counting(), listOf(note), writable = true))
                    renderAgendaTable(root, listOf(item("a1", 1, "Haushalt")), canManage = true, onChanged = {}, prepNotes = view)
                    view.load()
                    awaitUntil("the editor") { element().allOf("details.lapis-prep-note textarea").size == 1 }
                    val area = element().allOf("textarea").single() as HTMLTextAreaElement
                    area.value = "noch nicht gespeichert"
                    area.dispatchEvent(Event("input"))
                }
                // the detail is rebuilt (an attachment was uploaded, an item added ...): a new view, the same Sitzung
                mountedForm("prep-agenda-draft-2") { root: Root, element ->
                    val view = PreparationNotesView("m1", rpc(Counting(), listOf(note), writable = true))
                    renderAgendaTable(root, listOf(item("a1", 1, "Haushalt")), canManage = true, onChanged = {}, prepNotes = view)
                    view.load()
                    awaitUntil("the editor") { element().allOf("details.lapis-prep-note textarea").size == 1 }
                    val area = element().allOf("textarea").single() as HTMLTextAreaElement
                    assertEquals("noch nicht gespeichert", area.value)
                    assertTrue(element().text().contains("Ungespeicherte Änderungen"))
                    assertTrue((element().querySelector("details.lapis-prep-note") as HTMLDetailsElement).open)
                }
            } finally {
                PreparationNoteDrafts.clear()
            }
        }
}
