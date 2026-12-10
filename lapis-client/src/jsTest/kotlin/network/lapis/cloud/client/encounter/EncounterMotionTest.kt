package network.lapis.cloud.client.encounter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** V1.9.360 -- the timing of a figure on the canvas: ease-out glide of 160 ms, a jump fades in over 120 ms. */
class EncounterMotionTest {
    private val a = EncounterMotionPoint(2.0, 3.0)
    private val b = EncounterMotionPoint(3.0, 3.0)

    private fun near(
        expected: Double,
        actual: Double,
    ) = assertTrue(kotlin.math.abs(expected - actual) < 1e-9, "expected $expected but was $actual")

    @Test
    fun theGlideStartsAtFrom_isEasedInTheMiddle_andEndsAtTo() {
        assertEquals(a, EncounterMotion.positionAt(a, b, startMs = 100.0, nowMs = 100.0))
        // half of the 160 ms: 1 - (1 - 0.5)^3 = 0.875
        near(2.875, EncounterMotion.positionAt(a, b, 100.0, 180.0).x)
        assertEquals(b, EncounterMotion.positionAt(a, b, 100.0, 260.0))
        assertEquals(b, EncounterMotion.positionAt(a, b, 100.0, 9_999.0))
    }

    @Test
    fun aNowBeforeTheStart_isClamped() {
        assertEquals(a, EncounterMotion.positionAt(a, b, startMs = 100.0, nowMs = 50.0))
        near(0.0, EncounterMotion.easeOutCubic(-3.0))
        near(1.0, EncounterMotion.easeOutCubic(7.0))
    }

    @Test
    fun moreThanTwoTilesIsAJump_diagonalIncluded() {
        assertFalse(EncounterMotion.isJump(0, 0, 1, 0))
        assertFalse(EncounterMotion.isJump(0, 0, 2, 0))
        assertTrue(EncounterMotion.isJump(0, 0, 3, 0))
        assertFalse(EncounterMotion.isJump(0, 0, 2, 2))
        assertTrue(EncounterMotion.isJump(0, 0, 3, 1))
        assertTrue(EncounterMotion.isJump(5, 5, 1, 6))
    }

    @Test
    fun theFadeOfAJump_runsFromZeroToOneInOneHundredTwentyMilliseconds() {
        near(0.0, EncounterMotion.fadeAlphaAt(100.0, 100.0))
        near(0.5, EncounterMotion.fadeAlphaAt(100.0, 160.0))
        near(1.0, EncounterMotion.fadeAlphaAt(100.0, 220.0))
        near(1.0, EncounterMotion.fadeAlphaAt(100.0, 5_000.0))
        near(0.0, EncounterMotion.fadeAlphaAt(100.0, 0.0))
    }

    @Test
    fun aMotionIsSettledAfterItsDuration() {
        assertFalse(EncounterMotion.isSettled(100.0, 259.0, jump = false))
        assertTrue(EncounterMotion.isSettled(100.0, 260.0, jump = false))
        assertFalse(EncounterMotion.isSettled(100.0, 219.0, jump = true))
        assertTrue(EncounterMotion.isSettled(100.0, 220.0, jump = true))
    }
}
