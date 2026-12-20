package network.lapis.cloud.client

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationGapEntryDto
import network.lapis.cloud.shared.domain.MeetingInvitationGapReason
import network.lapis.cloud.shared.domain.MeetingInvitationGapsDto
import network.lapis.cloud.shared.domain.MeetingStatus
import org.w3c.dom.HTMLElement
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** V1.9.378 -- the list of members who have to be invited another way. */
class InvitationGapDisclosureDomTest {
    private val meeting =
        MeetingDto(
            id = "meeting-1",
            committeeId = "committee-1",
            committeeName = "Vorstand",
            title = "Sitzung",
            scheduledAt = LocalDateTime(2027, 1, 5, 19, 0),
            location = null,
            format = MeetingFormat.ONLINE,
            status = MeetingStatus.PLANNED,
            calledById = null,
            calledByDisplayName = null,
            calledAt = null,
            chairMemberId = null,
            chairDisplayName = null,
            minuteTakerMemberId = null,
            minuteTakerDisplayName = null,
            protocolDocumentId = null,
            createdAt = LocalDateTime(2026, 12, 1, 10, 0),
        )

    private fun gaps(mailEnabled: Boolean = true) =
        MeetingInvitationGapsDto(
            mailEnabled = mailEnabled,
            consentRequired = true,
            dispatched = false,
            audienceCount = 2,
            sentCount = 0,
            entries =
                listOf(
                    MeetingInvitationGapEntryDto("m-1", "Erik Weber", MeetingInvitationGapReason.NO_CONSENT, hasPostalAddress = false),
                ),
        )

    private fun HTMLElement.hasText(fragment: String) = textContent.orEmpty().contains(fragment)

    @Test
    fun theList_isClosedUntilOpened_andNamesReasonAndPostalAddress(): Promise<Unit> =
        formTest {
            mountedForm("gap-open") { root, element ->
                renderInvitationGapDisclosure(root, meeting, canManage = true, isBoardOrAdmin = false, load = { gaps() })
                awaitUntil("button") { element().hasText("auf anderem Weg einladen müssen") }
                val toggle = element().buttonNamed("Mitglieder, die Sie auf anderem Weg einladen müssen")
                assertEquals("false", toggle.getAttribute("aria-expanded"))
                toggle.click()
                awaitUntil("table") { element().hasText("Erik Weber") }
                assertEquals("true", toggle.getAttribute("aria-expanded"))
                assertTrue(element().hasText("keine Einwilligung"))
                assertTrue(element().hasText("Nein"))
                assertTrue(element().hasText("erstellt der Vorstand"))
            }
        }

    @Test
    fun nothingIsShown_whileTheMailIsOff(): Promise<Unit> =
        formTest {
            mountedForm("gap-off") { root, element ->
                var loaded = false
                renderInvitationGapDisclosure(root, meeting, canManage = true, isBoardOrAdmin = true, load = {
                    loaded = true
                    gaps(mailEnabled = false)
                })
                awaitUntil("loaded") { loaded }
                assertFalse(element().hasText("auf anderem Weg"))
            }
        }
}
