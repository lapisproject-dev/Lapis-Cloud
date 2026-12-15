package network.lapis.cloud.client

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** V1.9.376 -- the DOM-free logic of the motion scheduling form: preselection, option label, what blocks the submit. */
class MotionScheduleLogicTest {
    private fun meeting(
        id: String,
        at: LocalDateTime,
        passed: Boolean,
    ) = MeetingDto(
        id = id,
        committeeId = "c1",
        committeeName = "Vorstand",
        title = "Sitzung $id",
        scheduledAt = at,
        location = null,
        format = MeetingFormat.IN_PERSON,
        status = MeetingStatus.PLANNED,
        calledById = null,
        calledByDisplayName = null,
        calledAt = null,
        chairMemberId = null,
        chairDisplayName = null,
        minuteTakerMemberId = null,
        minuteTakerDisplayName = null,
        protocolDocumentId = null,
        createdAt = LocalDateTime(2027, 1, 1, 8, 0),
        motionDeadlinePassed = passed,
    )

    private val early = meeting("a", LocalDateTime(2027, 2, 1, 19, 0), passed = true)
    private val later = meeting("b", LocalDateTime(2027, 3, 1, 19, 0), passed = false)
    private val latest = meeting("c", LocalDateTime(2027, 4, 1, 19, 0), passed = false)

    @Test
    fun default_isTheEarliestSitzungWithAnOpenDeadline() {
        assertEquals("b", defaultScheduleMeetingId(listOf(latest, early, later)))
    }

    @Test
    fun default_fallsBackToTheEarliestWhenEveryDeadlineHasPassed() {
        val second = meeting("z", LocalDateTime(2027, 5, 1, 19, 0), passed = true)
        assertEquals("a", defaultScheduleMeetingId(listOf(second, early)))
    }

    @Test
    fun default_isNullForAnEmptyList() {
        assertNull(defaultScheduleMeetingId(emptyList()))
    }

    @Test
    fun problem_noneWithoutSitzungOrWithAnOpenDeadline() {
        assertNull(scheduleFormProblem(null, urgent = false, reason = ""))
        assertNull(scheduleFormProblem(later, urgent = false, reason = ""))
    }

    @Test
    fun problem_passedDeadlineNeedsTheUrgentTick() {
        assertEquals(ScheduleFormProblem.URGENT_REQUIRED, scheduleFormProblem(early, urgent = false, reason = "x".repeat(50)))
    }

    @Test
    fun problem_reasonLengthIsMeasuredTrimmedWithBothLimitsInclusive() {
        assertEquals(
            ScheduleFormProblem.REASON_LENGTH,
            scheduleFormProblem(early, urgent = true, reason = "x".repeat(URGENT_REASON_MIN - 1)),
        )
        assertEquals(ScheduleFormProblem.REASON_LENGTH, scheduleFormProblem(early, urgent = true, reason = " " + "x".repeat(19) + " "))
        assertNull(scheduleFormProblem(early, urgent = true, reason = "x".repeat(URGENT_REASON_MIN)))
        assertNull(scheduleFormProblem(early, urgent = true, reason = " " + "x".repeat(URGENT_REASON_MIN) + " "))
        assertNull(scheduleFormProblem(early, urgent = true, reason = "x".repeat(URGENT_REASON_MAX)))
        assertEquals(
            ScheduleFormProblem.REASON_LENGTH,
            scheduleFormProblem(early, urgent = true, reason = "x".repeat(URGENT_REASON_MAX + 1)),
        )
    }
}
