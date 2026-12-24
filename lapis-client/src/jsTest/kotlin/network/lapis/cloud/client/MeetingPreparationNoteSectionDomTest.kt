package network.lapis.cloud.client

import io.kvision.panel.Root
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.MeetingPreparationNoteDto
import network.lapis.cloud.shared.domain.MeetingPreparationNotesDto
import network.lapis.cloud.shared.domain.PreparationNoteSaveResultDto
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLTextAreaElement
import org.w3c.dom.events.Event
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** V1.9.387 -- the private preparation note of an agenda item, rendered for real in Chrome. */
class MeetingPreparationNoteSectionDomTest {
    private val at = LocalDateTime(2030, 5, 4, 19, 30)

    private class Calls {
        val saves = mutableListOf<Triple<String, Long, String>>()
        var answer: (Long, String) -> PreparationNoteSaveResultDto = { v, t ->
            PreparationNoteSaveResultDto(
                true,
                if (t.isEmpty()) {
                    0
                } else {
                    v +
                        1
                },
            )
        }
    }

    private fun rpc(calls: Calls) =
        PreparationNoteRpc(
            list = { MeetingPreparationNotesDto(it, true, emptyList()) },
            save = { _, item, version, body ->
                calls.saves += Triple(item, version, body)
                calls.answer(version, body)
            },
        )

    private fun HTMLElement.text(): String = textContent.orEmpty().replace(Regex("\\s+"), " ").trim()

    private fun HTMLTextAreaElement.type(text: String) {
        value = text
        dispatchEvent(Event("input"))
    }

    private suspend fun <T> withNote(
        note: MeetingPreparationNoteDto?,
        writable: Boolean,
        calls: Calls,
        block: suspend (HTMLElement, PreparationNoteHandle) -> T,
    ): T {
        PreparationNoteDrafts.clear()
        return mountedForm("prep-note") { root: Root, element ->
            val handle = renderPreparationNote(root, "m1", "a1", note, writable, rpc(calls))
            block(element(), handle)
        }
    }

    @Test
    fun theSection_isCollapsedByDefault_hasAHint_andTheCounter(): Promise<Unit> =
        formTest {
            withNote(null, true, Calls()) { el, _ ->
                val details = el.allOf("details.lapis-prep-note").single()
                assertFalse(details.hasAttribute("open"), "closed by default")
                assertTrue(el.text().contains("Vorbereitungsnotiz (nur für Vorsitz und Protokollführer)"))
                assertTrue(el.text().contains("erscheint nicht im Protokoll"))
                assertTrue(el.text().contains("0 von 8000 Zeichen"))
                assertEquals("8000", el.allOf("textarea").single().getAttribute("maxlength"))
                assertTrue(
                    el
                        .allOf("summary")
                        .single()
                        .getAttribute("class")
                        .orEmpty()
                        .contains("lapis-hit-24"),
                )
            }
        }

    @Test
    fun nothingIsSavedWhileTyping_andSavingNamesTheVersion(): Promise<Unit> =
        formTest {
            val calls = Calls()
            withNote(MeetingPreparationNoteDto("a1", "alt", 2, at), true, calls) { el, _ ->
                val area = el.allOf("textarea").single() as HTMLTextAreaElement
                assertTrue(el.text().contains(" – vorhanden"))
                area.type("neu")
                assertEquals(0, calls.saves.size, "typing saves nothing")
                area.dispatchEvent(Event("blur"))
                assertEquals(0, calls.saves.size, "leaving the field saves nothing")
                el.allOf("button").first { it.text() == "Notiz speichern" }.click()
                awaitUntil("saved") { calls.saves == listOf(Triple("a1", 2L, "neu")) }
                awaitUntil("status") { el.text().contains("Notiz gespeichert.") }
            }
        }

    @Test
    fun aRestoredDraft_keepsItsBaseVersion_soAColleaguesNewerNoteIsNotOverwrittenSilently(): Promise<Unit> =
        formTest {
            val calls = Calls()
            calls.answer = { _, _ -> PreparationNoteSaveResultDto(false, 3, "Kollege", at) }
            PreparationNoteDrafts.clear()
            try {
                mountedForm("prep-note-base-1") { root: Root, element ->
                    renderPreparationNote(root, "m1", "a1", MeetingPreparationNoteDto("a1", "alt", 2, at), true, rpc(calls))
                    (element().allOf("textarea").single() as HTMLTextAreaElement).type("mein Entwurf")
                }
                // rebuilt after the colleague saved version 3
                mountedForm("prep-note-base-2") { root: Root, element ->
                    renderPreparationNote(root, "m1", "a1", MeetingPreparationNoteDto("a1", "Kollege", 3, at), true, rpc(calls))
                    val area = element().allOf("textarea").single() as HTMLTextAreaElement
                    assertEquals("mein Entwurf", area.value)
                    element().allOf("button").first { it.text() == "Notiz speichern" }.click()
                    awaitUntil("saved") { calls.saves == listOf(Triple("a1", 2L, "mein Entwurf")) }
                    awaitUntil("conflict") { element().text().contains("Inzwischen geändert – bitte prüfen") }
                }
            } finally {
                PreparationNoteDrafts.clear()
            }
        }

    @Test
    fun aLostRace_keepsTheOwnText_showsTheNewerOneAsPlainText(): Promise<Unit> =
        formTest {
            val calls = Calls()
            calls.answer = { _, _ -> PreparationNoteSaveResultDto(false, 5, "<b>fremd</b>", at) }
            withNote(MeetingPreparationNoteDto("a1", "alt", 1, at), true, calls) { el, handle ->
                val area = el.allOf("textarea").single() as HTMLTextAreaElement
                area.type("mein Text")
                el.allOf("button").first { it.text() == "Notiz speichern" }.click()
                awaitUntil("conflict") { el.text().contains("Inzwischen geändert – bitte prüfen") }
                assertEquals("mein Text", area.value, "the own text stays")
                assertEquals("<b>fremd</b>", el.allOf(".protocol-conflict-body").single().text(), "plain text, not markup")
                assertEquals(0, el.allOf(".protocol-conflict-body b").size)
                assertEquals(5L, handle.controller.version, "the next save is a deliberate overwrite on the newer version")
            }
        }

    @Test
    fun aTextOverTheLimit_isNotSent(): Promise<Unit> =
        formTest {
            val calls = Calls()
            withNote(null, true, calls) { el, _ ->
                val area = el.allOf("textarea").single() as HTMLTextAreaElement
                area.removeAttribute("maxlength")
                area.type("x".repeat(8001))
                el.allOf("button").first { it.text() == "Notiz speichern" }.click()
                awaitUntil("refused") { el.text().contains("zu lang") }
                assertEquals(0, calls.saves.size)
            }
        }

    @Test
    fun aHeldSitzung_showsThePlainTextReadOnly(): Promise<Unit> =
        formTest {
            withNote(MeetingPreparationNoteDto("a1", "<i>Nur lesen</i>", 3, at), false, Calls()) { el, _ ->
                assertEquals(0, el.allOf("textarea").size)
                assertEquals(0, el.allOf("button").size)
                assertEquals("<i>Nur lesen</i>", el.allOf("pre.lapis-prep-note__readonly").single().text())
                assertTrue(el.text().contains("nur noch lesbar"))
            }
        }
}
