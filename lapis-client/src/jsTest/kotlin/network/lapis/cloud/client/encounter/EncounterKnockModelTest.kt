package network.lapis.cloud.client.encounter

import network.lapis.cloud.shared.domain.EncounterKnockIncomingDto
import network.lapis.cloud.shared.domain.EncounterKnockOwnDto
import network.lapis.cloud.shared.domain.EncounterKnockStateDto
import network.lapis.cloud.shared.domain.EncounterKnockStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** V1.9.366 -- the pure knock state machine: countdowns from the monotonic clock, one sentence per new request or status change, refusal = timeout. */
class EncounterKnockModelTest {
    private var now = 1_000.0
    private val model = EncounterKnockModel { now }

    private fun state(
        own: EncounterKnockOwnDto = EncounterKnockOwnDto(),
        incoming: List<EncounterKnockIncomingDto> = emptyList(),
    ) = EncounterKnockStateDto(enabled = true, own = own, incoming = incoming)

    @Test
    fun countdowns_followTheMonotonicClock_andNeverGoBelowZero() {
        model.apply(state(own = EncounterKnockOwnDto(status = EncounterKnockStatus.PENDING, table = 1, secondsLeft = 60)))
        now += 15_000.0
        assertEquals(45, model.ownSecondsLeft())
        now += 100_000.0
        assertEquals(0, model.ownSecondsLeft())
        assertTrue(model.waiting)
    }

    @Test
    fun aNewRequest_isAnnouncedOnce_notOnEveryPoll() {
        val row = EncounterKnockIncomingDto(requestId = "r1", initials = "AB", secondsLeft = 50)
        assertEquals(1, model.apply(state(incoming = listOf(row))).size)
        assertTrue(model.apply(state(incoming = listOf(row))).isEmpty())
        assertEquals(1, model.apply(state(incoming = listOf(row, row.let { EncounterKnockIncomingDto("r2", "CD", 40) }))).size)
    }

    @Test
    fun grantedAndClosed_areAnnouncedOnTheChangeOnly_andAClosedReadsTheSameForRefusalAndTimeout() {
        assertTrue(
            model.apply(state(own = EncounterKnockOwnDto(status = EncounterKnockStatus.PENDING, table = 1, secondsLeft = 60))).isEmpty(),
        )
        val granted = EncounterKnockOwnDto(status = EncounterKnockStatus.GRANTED, table = 1, secondsLeft = 30)
        assertEquals(1, model.apply(state(own = granted)).size)
        assertTrue(model.apply(state(own = granted)).isEmpty())
        val closed = EncounterKnockOwnDto(status = EncounterKnockStatus.CLOSED, table = 1, retryAfterSeconds = 20)
        val first = model.apply(state(own = closed))
        assertEquals(1, first.size)
        assertFalse(model.waiting)
        assertEquals(20, model.retrySecondsLeft())
    }

    @Test
    fun reset_forgetsEverything() {
        model.apply(state(own = EncounterKnockOwnDto(status = EncounterKnockStatus.PENDING, table = 1, secondsLeft = 60)))
        model.reset()
        assertEquals(EncounterKnockStatus.NONE, model.status)
        assertFalse(model.ticking)
        assertTrue(model.incoming.isEmpty())
    }
}
