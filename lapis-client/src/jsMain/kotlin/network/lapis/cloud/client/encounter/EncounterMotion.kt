package network.lapis.cloud.client.encounter

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class EncounterMotionPoint(
    val x: Double,
    val y: Double,
)

/**
 * V1.9.360 -- the DOM-free timing of a figure on the canvas map. A step of one tile glides in [STEP_MS] with an ease-out curve; a jump
 * ("Gehe zu ...", more than [JUMP_TILES] tiles) does not glide across the room: the figure stands at the target at once and fades in over
 * [JUMP_FADE_MS]. All functions are pure: the clock is a parameter.
 */
internal object EncounterMotion {
    const val STEP_MS = 160.0
    const val JUMP_FADE_MS = 120.0
    const val JUMP_TILES = 2

    fun isJump(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
    ): Boolean = max(abs(toX - fromX), abs(toY - fromY)) > JUMP_TILES

    /** 1 - (1 - t)^3, [t] clamped to 0..1. */
    fun easeOutCubic(t: Double): Double {
        val c = min(1.0, max(0.0, t))
        val inv = 1.0 - c
        return 1.0 - inv * inv * inv
    }

    fun positionAt(
        from: EncounterMotionPoint,
        to: EncounterMotionPoint,
        startMs: Double,
        nowMs: Double,
    ): EncounterMotionPoint {
        val e = easeOutCubic((nowMs - startMs) / STEP_MS)
        return EncounterMotionPoint(from.x + (to.x - from.x) * e, from.y + (to.y - from.y) * e)
    }

    /** 0 at the start of a jump, 1 after [JUMP_FADE_MS]. */
    fun fadeAlphaAt(
        startMs: Double,
        nowMs: Double,
    ): Double = min(1.0, max(0.0, (nowMs - startMs) / JUMP_FADE_MS))

    fun isSettled(
        startMs: Double,
        nowMs: Double,
        jump: Boolean,
    ): Boolean = nowMs - startMs >= (if (jump) JUMP_FADE_MS else STEP_MS)
}
