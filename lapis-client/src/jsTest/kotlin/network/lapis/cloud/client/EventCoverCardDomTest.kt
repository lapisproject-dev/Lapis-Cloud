package network.lapis.cloud.client

import dev.kilua.rpc.types.toDecimal
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.EventDto
import network.lapis.cloud.shared.domain.EventManageScope
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.EventVisibility
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLInputElement
import org.w3c.dom.events.Event
import org.w3c.files.File
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V1.9.252 -- the event cover card tells the admin the image is centre-cropped to 4:3, with and without a stored cover. */
class EventCoverCardDomTest {
    private val hint = "Wird mittig auf 4:3 zugeschnitten."

    private fun event(coverImageUrl: String?) =
        EventDto(
            id = "1",
            slug = "sommerfest",
            title = "Sommerfest",
            description = "Beschreibung",
            locationText = "Halle",
            onlineUrl = null,
            startsAt = LocalDateTime(2099, 11, 1, 18, 0),
            endsAt = LocalDateTime(2099, 11, 1, 20, 0),
            capacity = 10,
            feeAmount = 0.0.toDecimal(),
            feeCurrency = "EUR",
            status = EventStatus.PUBLISHED,
            visibility = EventVisibility.MEMBERS_ONLY,
            registrationClosesAt = null,
            occupiedSeats = 0,
            waitlistCount = 0,
            full = false,
            feeEditable = true,
            ownRegistrationStatus = null,
            publicUrl = null,
            manageScope = EventManageScope.FULL,
            coverImageUrl = coverImageUrl,
        )

    private fun HTMLElement.text(): String = textContent.orEmpty()

    @Test
    fun withoutACover_theEmptyTextAndTheCropHintAreVisible(): Promise<Unit> =
        formTest {
            mountedForm("event-cover-card-empty") { root, element ->
                renderEventCoverCard(root, event(coverImageUrl = null))
                val text = element().text()
                assertTrue(text.contains("Kein Titelbild"), "the empty-state text is shown")
                assertTrue(text.contains(hint), "the crop hint is shown")
                assertEquals(0, element().allOf("img").size, "no image without a cover")
            }
        }

    @Test
    fun withACover_theImageAndTheCropHintAreVisible(): Promise<Unit> =
        formTest {
            mountedForm("event-cover-card-url") { root, element ->
                renderEventCoverCard(root, event(coverImageUrl = "https://example.org/veranstaltung/sommerfest/bild?v=abcd1234"))
                assertEquals(1, element().allOf("img").size, "the stored cover is previewed")
                assertTrue(element().text().contains(hint), "the crop hint stays next to the image")
            }
        }

    private val pendingHint = "Noch nicht gespeichert"

    private fun choose(
        root: HTMLElement,
        name: String,
        type: String,
        size: Int = 16,
    ) {
        val input = assertNotNull(root.querySelector("input[type=file]") as? HTMLInputElement, "no file input")
        val transfer = js("new DataTransfer()")
        val bytes = js("new Uint8Array(size)")
        transfer.items.add(File(arrayOf<dynamic>(bytes), name, js("({type: type})")))
        input.asDynamic().files = transfer.files
        input.dispatchEvent(Event("change"))
    }

    private fun HTMLElement.fileInput() = querySelector("input[type=file]") as HTMLInputElement

    private fun <T> withRevokeSpy(
        revoked: MutableList<String>,
        block: () -> T,
    ): T {
        val urlClass = js("URL")
        val original = urlClass.revokeObjectURL
        urlClass.revokeObjectURL = { u: String ->
            revoked += u
            original.call(urlClass, u)
        }
        try {
            return block()
        } finally {
            urlClass.revokeObjectURL = original
        }
    }

    @Test
    fun deferred_validChoice_isPending_previewedAndAnnounced(): Promise<Unit> =
        formTest {
            mountedForm("event-cover-deferred-valid") { root, element ->
                val refs = renderEventCoverCard(root, event(coverImageUrl = null), deferred = true)
                choose(element(), "bild.png", "image/png")
                val pending = refs.pending()
                assertTrue(pending is PendingCover.Upload, "the choice is pending")
                assertEquals("bild.png", pending.file.name)
                val img = element().allOf("img")
                assertEquals(1, img.size)
                assertTrue(img[0].getAttribute("src").orEmpty().startsWith("blob:"), "blob preview")
                assertTrue(element().text().contains(pendingHint), "pending hint visible")
                assertEquals("", element().fileInput().value, "input cleared")
            }
        }

    @Test
    fun deferred_wrongType_andTooLarge_giveSeparateTexts_andKeepNothingPending(): Promise<Unit> =
        formTest {
            mountedForm("event-cover-deferred-invalid") { root, element ->
                val refs = renderEventCoverCard(root, event(coverImageUrl = null), deferred = true)
                choose(element(), "x.gif", "image/gif")
                assertNull(refs.pending())
                assertTrue(element().text().contains("Format wird nicht unterstützt"))
                choose(element(), "x.png", "image/png", size = 5 * 1024 * 1024 + 1)
                assertNull(refs.pending())
                assertTrue(element().text().contains("zu groß"))
                assertFalse(element().text().contains("Format wird nicht unterstützt"))
                assertEquals(0, element().allOf("img").size)
            }
        }

    @Test
    fun deferred_secondValidChoice_revokesOldUrl_andInvalidKeepsValid(): Promise<Unit> =
        formTest {
            mountedForm("event-cover-deferred-second") { root, element ->
                val revoked = mutableListOf<String>()
                withRevokeSpy(revoked) {
                    val refs = renderEventCoverCard(root, event(coverImageUrl = null), deferred = true)
                    choose(element(), "a.png", "image/png")
                    val first = element().allOf("img")[0].getAttribute("src").orEmpty()
                    choose(element(), "b.png", "image/png")
                    val second = element().allOf("img")[0].getAttribute("src").orEmpty()
                    assertTrue(first != second)
                    assertEquals(listOf(first), revoked, "only the old url is released")
                    assertEquals("b.png", (refs.pending() as PendingCover.Upload).file.name)
                    choose(element(), "c.gif", "image/gif")
                    assertEquals("b.png", (refs.pending() as PendingCover.Upload).file.name, "valid choice kept")
                    assertEquals(second, element().allOf("img")[0].getAttribute("src").orEmpty())
                    assertTrue(element().text().contains(pendingHint))
                    assertEquals("", element().fileInput().value)
                }
            }
        }

    @Test
    fun deferred_remove_afterChoice_andServerUrlNeverRevoked(): Promise<Unit> =
        formTest {
            mountedForm("event-cover-deferred-remove") { root, element ->
                val revoked = mutableListOf<String>()
                withRevokeSpy(revoked) {
                    val refs = renderEventCoverCard(root, event(coverImageUrl = "https://example.org/bild?v=1"), deferred = true)
                    choose(element(), "a.png", "image/png")
                    val blob = element().allOf("img")[0].getAttribute("src").orEmpty()
                    (element().buttonNamed("Entfernen")).click()
                    assertTrue(refs.pending() is PendingCover.Remove)
                    assertEquals(listOf(blob), revoked)
                    assertEquals(0, element().allOf("img").size)
                    assertFalse(element().text().contains(pendingHint))
                }
            }
        }

    @Test
    fun nonDeferred_hasUploadButton_noPendingHint(): Promise<Unit> =
        formTest {
            mountedForm("event-cover-nondeferred") { root, element ->
                val refs = renderEventCoverCard(root, event(coverImageUrl = null), deferred = false)
                choose(element(), "a.png", "image/png")
                assertNull(refs.pending())
                assertFalse(element().text().contains(pendingHint))
                element().buttonNamed("Hochladen").click()
            }
        }

    @Test
    fun coverFileProblem_typeBeforeSize_andFiveMbAllowed() {
        assertEquals(CoverFileProblem.WRONG_TYPE, coverFileProblem("image/gif", 10.0))
        assertEquals(CoverFileProblem.WRONG_TYPE, coverFileProblem("image/gif", 6.0 * 1024 * 1024))
        assertEquals(CoverFileProblem.TOO_LARGE, coverFileProblem("image/png", 5.0 * 1024 * 1024 + 1))
        assertNull(coverFileProblem("image/jpeg", 5.0 * 1024 * 1024))
    }
}
