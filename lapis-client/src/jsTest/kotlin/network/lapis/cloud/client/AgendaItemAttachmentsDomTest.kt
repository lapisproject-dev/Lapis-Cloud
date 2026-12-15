package network.lapis.cloud.client

import kotlinx.coroutines.delay
import network.lapis.cloud.shared.domain.AgendaItemAttachmentDto
import network.lapis.cloud.shared.domain.AgendaItemDto
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.events.Event
import org.w3c.files.File
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** V1.9.377 -- attachments on agenda items: the list under the title, the write controls, the lock, the upload pre-check. */
class AgendaItemAttachmentsDomTest {
    private class FakeHttp : AgendaAttachmentHttp {
        val uploads = mutableListOf<Pair<String, String>>()
        val deletes = mutableListOf<String>()
        var uploadAnswer: (String) -> MailingUploadOutcome = { MailingUploadOutcome.Created("new-id") }
        var deleteAnswer: String? = null

        override suspend fun upload(
            itemId: String,
            file: File,
        ): MailingUploadOutcome {
            uploads += itemId to file.name
            return uploadAnswer(file.name)
        }

        override suspend fun delete(attachmentId: String): String? {
            deletes += attachmentId
            return deleteAnswer
        }
    }

    private fun attachment(
        n: Int,
        name: String = "Anlage$n.pdf",
    ) = AgendaItemAttachmentDto("att-$n", name, "application/pdf", 1_200_000L)

    private fun item(attachments: List<AgendaItemAttachmentDto> = emptyList()) =
        AgendaItemDto("ai-1", "meeting-9", 1, "Haushalt", null, null, null, attachments = attachments)

    private fun chooseFiles(
        root: HTMLElement,
        vararg names: String,
    ) {
        val input = assertNotNull(root.querySelector("input[type=file]") as? HTMLInputElement, "no file input")
        val transfer = js("new DataTransfer()")
        names.forEach { transfer.items.add(File(arrayOf<dynamic>("%PDF-1.4"), it, js("({type: 'application/pdf'})"))) }
        input.asDynamic().files = transfer.files
        input.dispatchEvent(Event("change"))
    }

    @Test
    fun withoutFiles_thereIsNoList_andNoWriteControlsForAReader(): Promise<Unit> =
        formTest {
            mountedForm("agatt-empty") { root, element ->
                renderAgendaTable(root, listOf(item()), canManage = false, onChanged = {})
                awaitUntil("the table") { element().querySelector("table") != null }
                assertTrue(element().querySelector(".lapis-agenda-attachments") == null)
                assertTrue(element().allOf("button").isEmpty())
                assertTrue(element().querySelector("input[type=file]") == null)
            }
        }

    @Test
    fun aReaderSeesTheLinks_withoutRemoveButtons(): Promise<Unit> =
        formTest {
            mountedForm("agatt-read") { root, element ->
                renderAgendaTable(root, listOf(item(listOf(attachment(1), attachment(2)))), canManage = false, onChanged = {})
                awaitUntil("the list") { element().querySelector(".lapis-agenda-attachments") != null }
                val links = element().allOf(".lapis-agenda-attachments a")
                assertEquals(2, links.size)
                assertEquals("/api/meetings/agenda-attachments/att-1/download", links[0].getAttribute("href"))
                assertEquals("noopener", links[0].getAttribute("rel"))
                assertTrue(links[0].getAttribute("target") == null)
                assertTrue(links[0].getAttribute("aria-label").orEmpty().contains("PDF"))
                assertTrue(element().allOf("button").isEmpty())
            }
        }

    @Test
    fun hostileFileNames_stayInertText(): Promise<Unit> =
        formTest {
            val forged = KV_I18N_MARKER + I18N_VALUE_SENTINEL + MONEY_KIND_LTR + "9999.pdf"
            mountedForm("agatt-hostile") { root, element ->
                renderAgendaTable(
                    root,
                    listOf(item(listOf(attachment(1, "<img src=x onerror=alert(1)>.pdf"), attachment(2, forged)))),
                    canManage = false,
                    onChanged = {},
                )
                awaitUntil("the list") { element().querySelector(".lapis-agenda-attachments") != null }
                assertTrue(element().querySelector(".lapis-agenda-attachments img") == null)
                val text = element().textContent.orEmpty()
                assertFalse(text.contains(KV_I18N_MARKER), text)
                assertFalse(text.contains(I18N_VALUE_SENTINEL), text)
            }
        }

    @Test
    fun aManagerWithoutActiveMembership_getsNoAttachmentControls(): Promise<Unit> =
        formTest {
            mountedForm("agatt-nomember") { root, element ->
                renderAgendaTable(
                    root,
                    listOf(item(listOf(attachment(1)))),
                    canManage = true,
                    onChanged = {},
                    attachmentHttp = FakeHttp(),
                    canAttach = false,
                )
                awaitUntil("the list") { element().querySelector(".lapis-agenda-attachments") != null }
                assertTrue(element().querySelector("button[aria-label='Datei an „Haushalt“ anhängen']") == null)
                assertTrue(element().querySelector("button[aria-label='„Anlage1.pdf“ von Punkt 1 entfernen']") == null)
                assertTrue(element().querySelector("input[type=file]") == null)
            }
        }

    @Test
    fun theRecordingOffice_hasAttachAndRemoveButtons_untilTheSessionIsLocked(): Promise<Unit> =
        formTest {
            mountedForm("agatt-manage") { root, element ->
                renderAgendaTable(root, listOf(item(listOf(attachment(1)))), canManage = true, onChanged = {}, attachmentHttp = FakeHttp())
                awaitUntil("the attach button") { element().querySelector("button[aria-label='Datei an „Haushalt“ anhängen']") != null }
                val remove = element().querySelector("button[aria-label='„Anlage1.pdf“ von Punkt 1 entfernen']")
                assertNotNull(remove)
                assertTrue(element().querySelector("button[aria-label='Datei an „Haushalt“ anhängen'] i.fa-paperclip") != null)
            }
            mountedForm("agatt-locked") { root, element ->
                renderAgendaTable(
                    root,
                    listOf(item(listOf(attachment(1)))),
                    canManage = true,
                    onChanged = {},
                    locked = true,
                    attachmentHttp = FakeHttp(),
                )
                awaitUntil("the list") { element().querySelector(".lapis-agenda-attachments") != null }
                assertTrue(element().querySelector("button[aria-label='Datei an „Haushalt“ anhängen']") == null)
                assertTrue(element().querySelector("button[aria-label='„Anlage1.pdf“ von Punkt 1 entfernen']") == null)
                assertTrue(element().querySelector("input[type=file]") == null)
                assertEquals(1, element().allOf(".lapis-agenda-attachments a").size, "the files stay readable")
            }
        }

    @Test
    fun removing_asksFirst_thenDeletesOnce_andReloads(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            mountedForm("agatt-remove") { root, element ->
                var changed = 0
                renderAgendaTable(
                    root,
                    listOf(item(listOf(attachment(1)))),
                    canManage = true,
                    onChanged = { changed++ },
                    attachmentHttp = http,
                )
                awaitUntil("the remove button") {
                    element().querySelector("button[aria-label='„Anlage1.pdf“ von Punkt 1 entfernen']") !=
                        null
                }
                (element().querySelector("button[aria-label='„Anlage1.pdf“ von Punkt 1 entfernen']") as HTMLElement).click()
                awaitUntil(
                    "the confirmation",
                ) {
                    kotlinx.browser.document
                        .querySelector(".modal.show")
                        ?.textContent
                        .orEmpty()
                        .contains("Anlage1.pdf")
                }
                delay(80)
                assertTrue(http.deletes.isEmpty(), "nothing before the confirmation")
                val confirm = lastOpenModal().buttonNamed("Entfernen")
                confirm.click()
                confirm.click()
                awaitUntil("the delete") { http.deletes.isNotEmpty() && changed > 0 }
                assertEquals(listOf("att-1"), http.deletes)
                assertEquals(1, changed)
            }
        }

    @Test
    fun theSixthFile_isRefusedBeforeAnyRequest_withAnAlertLine(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            mountedForm("agatt-precheck") { root, element ->
                renderAgendaTable(
                    root,
                    listOf(item((1..5).map { attachment(it) })),
                    canManage = true,
                    onChanged = {},
                    attachmentHttp = http,
                )
                awaitUntil("the input") { element().querySelector("input[type=file]") != null }
                chooseFiles(element(), "sechs.pdf")
                awaitUntil("the alert") { element().querySelector("[role=alert]") != null }
                assertTrue(http.uploads.isEmpty(), "no request for a refused file")
                val alert = element().querySelector("[role=alert]") as HTMLElement
                assertTrue(alert.textContent.orEmpty().contains("höchstens 5 Anhänge"), alert.textContent.orEmpty())
                assertTrue(alert.querySelector("button[aria-label='Meldung schließen']") != null)
            }
        }

    @Test
    fun anUpload_sendsTheItemId_andReloadsOnSuccess(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            mountedForm("agatt-upload") { root, element ->
                var changed = 0
                renderAgendaTable(root, listOf(item()), canManage = true, onChanged = { changed++ }, attachmentHttp = http)
                awaitUntil("the input") { element().querySelector("input[type=file]") != null }
                chooseFiles(element(), "protokoll.pdf", "anlage.pdf")
                awaitUntil("both uploads") { http.uploads.size == 2 && changed > 0 }
                assertEquals(listOf("ai-1" to "protokoll.pdf", "ai-1" to "anlage.pdf"), http.uploads)
                assertEquals(1, changed)
            }
        }

    @Test
    fun aLockedAnswer_showsTheLockedText_andReloads(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            http.uploadAnswer = { MailingUploadOutcome.Refused(409, "LOCKED") }
            mountedForm("agatt-locked-answer") { root, element ->
                var changed = 0
                renderAgendaTable(root, listOf(item()), canManage = true, onChanged = { changed++ }, attachmentHttp = http)
                awaitUntil("the input") { element().querySelector("input[type=file]") != null }
                chooseFiles(element(), "a.pdf", "b.pdf")
                awaitUntil("the alert") { element().querySelector("[role=alert]") != null }
                awaitUntil("the reload") { changed > 0 }
                assertEquals(1, http.uploads.size, "the batch stops at LOCKED")
                assertTrue(element().textContent.orEmpty().contains("Die Sitzung ist abgeschlossen."))
            }
        }

    @Test
    fun theHint_namesTheLimits_orTheLock(): Promise<Unit> =
        formTest {
            mountedForm("agatt-hint") { root, element ->
                renderAgendaAttachmentHint(root, locked = false)
                assertTrue(element().textContent.orEmpty().contains("bis zu 5 Dateien"))
            }
            mountedForm("agatt-hint-locked") { root, element ->
                renderAgendaAttachmentHint(root, locked = true)
                assertTrue(element().textContent.orEmpty().contains("Die Sitzung ist abgeschlossen."))
            }
        }
}
