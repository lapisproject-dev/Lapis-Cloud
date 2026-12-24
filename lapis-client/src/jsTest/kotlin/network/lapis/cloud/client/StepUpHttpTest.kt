package network.lapis.cloud.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** V1.9.388: the pure status mapping of the password confirmation and the restore answers added for it. */
class StepUpHttpTest {
    @Test
    fun stepUpStatus_mapsEachAnswerToItsOwnResult() {
        assertEquals(StepUpResult.Confirmed, stepUpResultOf(204))
        assertEquals(StepUpResult.WrongPassword, stepUpResultOf(401))
        assertEquals(StepUpResult.Locked, stepUpResultOf(429))
        assertEquals(StepUpResult.Unavailable, stepUpResultOf(409))
        assertEquals(StepUpResult.Failed(500), stepUpResultOf(500))
    }

    @Test
    fun stepUpErrorTexts_areDistinctPerFailure() {
        val texts =
            listOf(StepUpResult.WrongPassword, StepUpResult.Locked, StepUpResult.Unavailable, StepUpResult.Failed(0)).map {
                stepUpErrorText(it)
            }
        assertEquals(texts.size, texts.toSet().size)
    }

    @Test
    fun restore403StepUpRequired_andOmittedAck409_areNamedNotFoldedIntoNonEmptyTarget() {
        assertIs<RestoreOutcome.Other>(parseRestoreOutcome(403, "STEP_UP_REQUIRED"))
        val omitted = parseRestoreOutcome(409, "RESTORE_OMITTED_ACK_REQUIRED")
        assertIs<RestoreOutcome.Other>(omitted)
        assertNotEquals<RestoreOutcome>(RestoreOutcome.NonEmptyTarget("RESTORE_OMITTED_ACK_REQUIRED"), omitted)
        assertIs<RestoreOutcome.NonEmptyTarget>(parseRestoreOutcome(409, "Target database is not empty"))
    }
}
