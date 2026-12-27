package network.lapis.cloud.client

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.BallotSlotDto
import network.lapis.cloud.shared.domain.BallotSlotState
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.ProxyCarryReason
import network.lapis.cloud.shared.domain.WrittenResolutionDto
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.w3c.dom.HTMLElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** V1.9.402 -- no result before the decision, the slot list, and the deadline choice without "Ohne Frist". */
class DecisionPathsDomTest {
    private fun dto(
        status: WrittenResolutionStatus,
        canVote: Boolean,
    ) = WrittenResolutionDto(
        id = "w-1",
        committeeId = "c-1",
        committeeName = "Vorstand",
        title = "Umlauf",
        text = "Beschlusstext",
        rule = WrittenResolutionRule.UNANIMOUS_CONSENT,
        majority = null,
        status = status,
        notReachedReason = null,
        startedByDisplayName = "Anna",
        startedAt = LocalDateTime(2030, 1, 1, 10, 0),
        closesAt = LocalDateTime(2030, 1, 8, 10, 0),
        electorateFrozenAt = LocalDateTime(2030, 1, 1, 10, 0),
        electorateCount = 3,
        decidedAt = null,
        votesYes = if (status == WrittenResolutionStatus.OPEN) null else 3,
        votesNo = if (status == WrittenResolutionStatus.OPEN) null else 0,
        votesAbstain = if (status == WrittenResolutionStatus.OPEN) null else 0,
        votesMissing = if (status == WrittenResolutionStatus.OPEN) null else 0,
        resolutionNumber = null,
        ownAnswer = if (canVote) null else ElectionAnswer.YES,
        canVote = canVote,
        participationCount = null,
    )

    private fun HTMLElement.text() = textContent.orEmpty()

    @Test
    fun anOpenResolutionShowsNoResultAndNoParticipation() {
        withMountedRoot("written-open") { root, element ->
            root.renderWrittenResolutionDetail(dto(WrittenResolutionStatus.OPEN, canVote = true))
            val text = element().text()
            assertFalse(text.contains("Ergebnis"), text)
            assertFalse(text.contains("Beteiligung"), text)
            assertFalse(text.contains("keine Stimme"), text)
            assertTrue(text.contains("Eine Enthaltung zählt hier wie ein Nein"), text)
            assertEquals(3, element().querySelectorAll("input[type=radio]").length)
        }
    }

    @Test
    fun aDecidedResolutionShowsTheFiguresAndNoBallot() {
        withMountedRoot("written-decided") { root, element ->
            root.renderWrittenResolutionDetail(dto(WrittenResolutionStatus.ADOPTED, canVote = false))
            val text = element().text()
            assertTrue(text.contains("Ergebnis"), text)
            assertTrue(text.contains("Ja 3, Nein 0"), text)
            assertEquals(0, element().querySelectorAll("input[type=radio]").length)
        }
    }

    @Test
    fun theSlotListAppearsOnlyWithCarriedOrTransferredVotes() {
        val own = BallotSlotDto(memberId = "m-1", displayName = "Ich", own = true, state = BallotSlotState.OPEN)
        val carried = BallotSlotDto(memberId = "m-2", displayName = "Berta", own = false, state = BallotSlotState.OPEN)
        assertFalse(showsBallotSlots(listOf(own)))
        assertTrue(showsBallotSlots(listOf(own, carried)))
        assertTrue(
            showsBallotSlots(
                listOf(own.copy(state = BallotSlotState.NOT_APPLICABLE, reason = ProxyCarryReason.TRANSFERRED)),
            ),
        )
    }

    @Test
    fun theDeadlineChoiceCanBeWithoutNoDeadline_andTheDefaultIsUnchanged() {
        withMountedRoot("deadline-required") { root, element ->
            val form = root.lapisForm()
            val choice = form.deadlineChoice(now = { LocalDateTime(2030, 1, 1, 10, 0) }, allowNoDeadline = false, defaultDays = 7)
            assertFalse(element().text().contains("Ohne Frist"))
            assertEquals(LocalDateTime(2030, 1, 8, 10, 0), choice.selected())
        }
        withMountedRoot("deadline-default") { root, element ->
            val choice = root.lapisForm().deadlineChoice(now = { LocalDateTime(2030, 1, 1, 10, 0) })
            assertTrue(element().text().contains("Ohne Frist"))
            assertEquals(null, choice.selected())
        }
    }
}
