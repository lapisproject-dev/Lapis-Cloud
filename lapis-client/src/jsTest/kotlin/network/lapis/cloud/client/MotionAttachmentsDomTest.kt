package network.lapis.cloud.client

import io.kvision.panel.vPanel
import kotlinx.browser.document
import kotlinx.coroutines.CompletableDeferred
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MotionAttachmentDto
import network.lapis.cloud.shared.domain.MotionDto
import network.lapis.cloud.shared.domain.MotionInput
import network.lapis.cloud.shared.domain.MotionStatus
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.KeyboardEventInit
import org.w3c.files.File
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.369 -- attachments on motions: the form section, the submit gating, the detail list and the compact conference links. */
class MotionAttachmentsDomTest {
    private class FakeHttp : PendingAttachmentHttp {
        val uploads = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        var pending: List<PendingAttachmentInfo>? = emptyList()
        var gate: CompletableDeferred<Unit>? = null
        var answer: (String) -> MailingUploadOutcome = { name -> MailingUploadOutcome.Created("att-${name.substringBefore('.')}") }

        override suspend fun upload(file: File): MailingUploadOutcome {
            uploads += file.name
            gate?.await()
            return answer(file.name)
        }

        override suspend fun listPending(): List<PendingAttachmentInfo>? = pending

        override suspend fun delete(attachmentId: String): String? {
            deletes += attachmentId
            return null
        }
    }

    private class FakeSubmitter : MotionSubmitter {
        val plain = mutableListOf<MotionInput>()
        val withIds = mutableListOf<Pair<MotionInput, List<String>>>()

        override suspend fun submitMotion(input: MotionInput): MotionDto? {
            plain += input
            return motion()
        }

        override suspend fun submitMotionWithAttachments(
            input: MotionInput,
            attachmentIds: List<String>,
        ): MotionDto? {
            withIds += input to attachmentIds
            return motion()
        }
    }

    private companion object {
        fun committee() =
            CommitteeDto(
                id = "committee-1",
                name = "Vorstand",
                type = CommitteeType.EXECUTIVE_BOARD,
                description = "",
                active = true,
                quorumPercent = 50,
                createdAt = LocalDateTime(2026, 1, 1, 0, 0),
            )

        fun motion(attachments: List<MotionAttachmentDto> = emptyList()) =
            MotionDto(
                id = "motion-3",
                targetCommitteeId = "committee-1",
                targetCommitteeName = "Vorstand",
                targetCommitteeType = CommitteeType.EXECUTIVE_BOARD,
                title = "Hauptantrag",
                rationale = "",
                text = "Text",
                effectiveText = "Text",
                submitterMemberId = "m1",
                submitterDisplayName = "Amara",
                status = MotionStatus.SUBMITTED,
                submittedAt = LocalDateTime(2026, 8, 1, 12, 0),
                reviewedById = null,
                reviewedByDisplayName = null,
                reviewedAt = null,
                reviewNote = null,
                meetingId = null,
                agendaItemId = null,
                resolutionId = null,
                attachments = attachments,
            )
    }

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

    private fun HTMLElement.fillMotion() {
        typeInto("Titel", "Neuer Antrag")
        typeInto("Antragstext", "Der Verein möge beschließen.")
    }

    @Test
    fun theForm_hasTheSectionTheButtonAndTheThreeHints(): Promise<Unit> =
        formTest {
            mountedForm("mat-markup") { root, element ->
                renderMotionSubmissionForm(root, listOf(committee()), emptyList(), onSubmitted = {}, attachmentHttp = FakeHttp())
                val text = element().textContent.orEmpty()
                assertTrue(text.contains("Anhänge"), text)
                assertTrue(element().buttonNamed("Datei anhängen").querySelector("i.fa-paperclip") != null)
                assertTrue(text.contains("Bis zu 5 Dateien, je höchstens 10 MB, zusammen höchstens 20 MB."), text)
                assertTrue(text.contains("Anhänge sehen alle Mitglieder, wie den Antragstext. Lapis prüft Dateien nicht auf Viren."), text)
                assertTrue(text.contains("Nach dem Einreichen lassen sich Anhänge nicht mehr ändern oder entfernen."), text)
            }
        }

    @Test
    fun whileAFileUploads_theSubmitIsBlocked_thenItSendsTheIds(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            http.gate = CompletableDeferred()
            val submitter = FakeSubmitter()
            mountedForm("mat-submit") { root, element ->
                renderMotionSubmissionForm(
                    root,
                    listOf(committee()),
                    emptyList(),
                    onSubmitted = {},
                    attachmentHttp = http,
                    submitter = submitter,
                )
                element().fillMotion()
                chooseFiles(element(), "Vertrag.pdf")
                awaitUntil("blocked while uploading") { element().buttonNamed("Antrag einreichen").hasAttribute("disabled") }
                assertTrue(element().textContent.orEmpty().contains("Bitte warten Sie, bis alle Anhänge hochgeladen sind"))
                http.gate?.complete(Unit)
                awaitUntil("unblocked") { !element().buttonNamed("Antrag einreichen").hasAttribute("disabled") }
                element().buttonNamed("Antrag einreichen").click()
                awaitUntil("submitted with ids") { submitter.withIds.size == 1 }
                assertEquals(listOf("att-Vertrag"), submitter.withIds.single().second)
                assertTrue(submitter.plain.isEmpty())
            }
        }

    @Test
    fun withoutAttachments_theOldSubmitIsUsed(): Promise<Unit> =
        formTest {
            val submitter = FakeSubmitter()
            mountedForm("mat-plain") { root, element ->
                renderMotionSubmissionForm(
                    root,
                    listOf(committee()),
                    emptyList(),
                    onSubmitted = {},
                    attachmentHttp = FakeHttp(),
                    submitter = submitter,
                )
                element().fillMotion()
                element().buttonNamed("Antrag einreichen").click()
                awaitUntil("plain submit") { submitter.plain.size == 1 }
                assertTrue(submitter.withIds.isEmpty())
            }
        }

    @Test
    fun aFailedUpload_blocksTheSubmit_untilItIsRemoved(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            http.answer = { MailingUploadOutcome.Refused(status = 422, code = "TYPE") }
            mountedForm("mat-failed") { root, element ->
                renderMotionSubmissionForm(root, listOf(committee()), emptyList(), onSubmitted = {}, attachmentHttp = http)
                chooseFiles(element(), "Vertrag.pdf")
                awaitUntil("failed shown") { element().textContent.orEmpty().contains("Fehlgeschlagen") }
                assertTrue(element().buttonNamed("Antrag einreichen").hasAttribute("disabled"))
                element().iconButtonNamed("„Vertrag.pdf“ entfernen").click()
                awaitUntil("unblocked") { !element().buttonNamed("Antrag einreichen").hasAttribute("disabled") }
            }
        }

    @Test
    fun aPendingFileOfTheServer_isListedAgain(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            http.pending = listOf(PendingAttachmentInfo("srv-1", "Alt.pdf", 10))
            mountedForm("mat-reload") { root, element ->
                renderMotionSubmissionForm(root, listOf(committee()), emptyList(), onSubmitted = {}, attachmentHttp = http)
                awaitUntil("listed") { element().textContent.orEmpty().contains("Alt.pdf") }
            }
        }

    /** The collapsible host of the real screen: header with action slot, the controller, the form with its Cancel button. */
    private fun mountCollapsible(
        root: io.kvision.panel.Root,
        http: FakeHttp,
    ) {
        val header = root.pageHeader("Anträge")
        val host = root.vPanel(spacing = 6)
        collapsibleCreateForm<Unit>(
            actionSlot = header.actionSlot,
            formHost = host,
            buttonLabel = "Neuer Antrag",
            formId = "mat-collapsible",
        ) { _, close ->
            renderMotionSubmissionForm(this, listOf(committee()), emptyList(), onSubmitted = {}, collapse = close, attachmentHttp = http)
        }
    }

    @Test
    fun cancel_keepEditing_keepsTheUploads_discardDeletesThem(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            mountedForm("mat-cancel") { root, element ->
                mountCollapsible(root, http)
                openCreateForm(element(), "mat-collapsible")
                element().fillMotion()
                chooseFiles(element(), "Vertrag.pdf", "Plan.pdf")
                awaitUntil("uploaded") { http.uploads.size == 2 && !element().buttonNamed("Antrag einreichen").hasAttribute("disabled") }
                element().buttonNamed("Abbrechen").click()
                awaitUntil("asked") { document.querySelector(".modal.show") != null }
                lastOpenModal().buttonNamed("Weiter bearbeiten").click()
                awaitUntil("dialog gone") { document.querySelector(".modal.show") == null }
                assertTrue(http.deletes.isEmpty(), "keep editing must not delete anything: ${http.deletes}")
                assertTrue(element().textContent.orEmpty().contains("Vertrag.pdf") && element().textContent.orEmpty().contains("Plan.pdf"))
                element().buttonNamed("Abbrechen").click()
                awaitUntil("asked again") { document.querySelector(".modal.show") != null }
                lastOpenModal().buttonNamed("Verwerfen").click()
                awaitUntil("both deleted") { http.deletes.toSet() == setOf("att-Vertrag", "att-Plan") }
            }
        }

    @Test
    fun escape_withOnlyAttachments_asksFirst_thenDiscards(): Promise<Unit> =
        formTest {
            val http = FakeHttp()
            mountedForm("mat-escape") { root, element ->
                mountCollapsible(root, http)
                openCreateForm(element(), "mat-collapsible")
                chooseFiles(element(), "Vertrag.pdf")
                awaitUntil("uploaded") { http.uploads.size == 1 && !element().buttonNamed("Antrag einreichen").hasAttribute("disabled") }
                val form = assertNotNull(element().querySelector("[id='mat-collapsible']") as? HTMLElement)
                form.dispatchEvent(KeyboardEvent("keydown", KeyboardEventInit(key = "Escape", bubbles = true, cancelable = true)))
                awaitUntil("asked") { document.querySelector(".modal.show") != null }
                assertTrue(http.deletes.isEmpty())
                lastOpenModal().buttonNamed("Verwerfen").click()
                awaitUntil("deleted") { http.deletes == listOf("att-Vertrag") }
            }
        }

    @Test
    fun theDetail_listsDownloadLinks_andNothingWithoutAttachments(): Promise<Unit> =
        formTest {
            mountedForm("mat-detail") { root, element ->
                root.vPanel {
                    renderMotionAttachmentList(
                        this,
                        motion(listOf(MotionAttachmentDto("a-1", "Vertrag.pdf", "application/pdf", 1234))),
                    )
                }
                val list = assertNotNull(element().querySelector("ul[aria-label=Anhänge]"))
                val link = assertNotNull(list.querySelector("a") as? HTMLElement)
                assertEquals("/api/motions/attachments/a-1/download", link.getAttribute("href"))
                assertEquals("noopener", link.getAttribute("rel"))
                assertNull(link.getAttribute("target"))
                assertTrue(list.textContent.orEmpty().contains("PDF"))
            }
            mountedForm("mat-detail-empty") { root, element ->
                root.vPanel { renderMotionAttachmentList(this, motion()) }
                assertFalse(element().textContent.orEmpty().contains("Anhänge"))
            }
        }

    @Test
    fun theConferenceCard_showsCompactLinks(): Promise<Unit> =
        formTest {
            mountedForm("mat-compact") { root, element ->
                root.vPanel {
                    renderMotionAttachmentLinksCompact(this, listOf(MotionAttachmentDto("a-2", "Plan.pdf", "application/pdf", 5)))
                }
                val link = assertNotNull(element().querySelector("ul.conference-meeting-motion-attachments a") as? HTMLElement)
                assertEquals("/api/motions/attachments/a-2/download", link.getAttribute("href"))
            }
        }
}
