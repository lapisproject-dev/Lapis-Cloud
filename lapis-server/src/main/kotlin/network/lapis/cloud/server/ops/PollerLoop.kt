package network.lapis.cloud.server.ops

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

private val logger = KotlinLogging.logger {}

/**
 * V1.9.390 -- the shared periodic loop. Each pass: [PollerLiveness.tickStarted], [tick], [PollerLiveness.tickFinished], then wait
 * [interval] (or until [wake] delivers, for `requestTick`-style pollers). Failure policy: cancellation is rethrown; a fatal error
 * (see [isFatalForBackgroundWork]) marks the liveness DEAD and is rethrown; every other throwable is logged (class name only) and the
 * loop continues. [delayFirst] waits before the first tick instead of after it.
 *
 * V1.9.395: while [gate] is closed (organisation restore) the tick is skipped, but the heartbeat keeps going, so `/healthz` does not
 * report STALLED during a long restore.
 */
internal fun CoroutineScope.launchPollerLoop(
    liveness: PollerLiveness,
    interval: () -> Duration,
    wake: ReceiveChannel<Unit>? = null,
    delayFirst: Boolean = false,
    gate: MaintenanceGate = MaintenanceGate.shared,
    tick: suspend () -> Unit,
): Job {
    liveness.markStarted()
    return launch {
        var first = true
        while (isActive) {
            if (!(first && delayFirst)) {
                liveness.tickStarted()
                val entered = gate.tryEnterBackground()
                try {
                    if (entered) tick()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    if (t.isFatalForBackgroundWork()) {
                        liveness.markDead()
                        throw t
                    }
                    logger.error { "${liveness.name}: tick failed (${t::class.simpleName})" }
                } finally {
                    if (entered) gate.exitBackground()
                }
                liveness.tickFinished()
            }
            first = false
            if (wake != null) {
                withTimeoutOrNull(interval()) { wake.receive() }
            } else {
                delay(interval())
            }
        }
    }
}
