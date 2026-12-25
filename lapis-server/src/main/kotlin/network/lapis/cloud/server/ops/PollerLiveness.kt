package network.lapis.cloud.server.ops

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

enum class LivenessStatus { OK, STALLED, DEAD }

/**
 * V1.9.390 -- heartbeat of one periodic background loop, read by `/healthz`. Only the monotonic clock is used (never the database
 * clock). A loop is STALLED when one tick runs longer than [maxTickDuration], or when no tick runs and the last one ended more than
 * `3 x interval + 1 minute` ago; DEAD after [markDead] (a fatal error ended the loop). [markStarted] sets the start time as the last beat; a loop that was
 * never started (feature switched off) is OK.
 */
class PollerLiveness(
    val name: String,
    private val expectedInterval: () -> Duration,
    private val maxTickDuration: Duration = 15.minutes,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val lock = Any()
    private var lastBeat: TimeMark = timeSource.markNow()
    private var tickStart: TimeMark? = null
    private var dead = false
    private var started = false

    fun tickStarted() =
        synchronized(lock) {
            tickStart = timeSource.markNow()
        }

    fun tickFinished() =
        synchronized(lock) {
            tickStart = null
            lastBeat = timeSource.markNow()
        }

    /** The loop was launched: from now on the clock runs. Before that (feature switched off) the status is OK. */
    fun markStarted() =
        synchronized(lock) {
            started = true
            dead = false
            tickStart = null
            lastBeat = timeSource.markNow()
        }

    fun markStopped() =
        synchronized(lock) {
            started = false
            tickStart = null
        }

    fun markDead() =
        synchronized(lock) {
            dead = true
        }

    fun status(): LivenessStatus =
        synchronized(lock) {
            if (dead) return LivenessStatus.DEAD
            if (!started) return LivenessStatus.OK
            val running = tickStart
            if (running != null) {
                return if (running.elapsedNow() > maxTickDuration) LivenessStatus.STALLED else LivenessStatus.OK
            }
            val allowed = expectedInterval() * 3 + 1.minutes
            if (lastBeat.elapsedNow() > allowed) LivenessStatus.STALLED else LivenessStatus.OK
        }
}
