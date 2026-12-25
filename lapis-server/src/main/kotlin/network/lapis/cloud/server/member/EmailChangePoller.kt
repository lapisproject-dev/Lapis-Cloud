package network.lapis.cloud.server.member

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.datetime.TimeZone
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}

/**
 * Welle V1.9.56 -- drives the time-based part of the address-change lifecycle: expires overdue changes, applies
 * confirmed path B0/C changes once their 72 hour warning period has elapsed, purges old resolved rows (see
 * [EmailChangeService.runDue]). Same shape as `CarpoolRetentionPoller`: always on (no feature flag, no external secret),
 * `start()`/`stop()` idempotent, [tick] exception-safe. Every due row is handled in its own transaction under the member
 * lock and a `status = PENDING` guard, so a repeated or concurrent run is idempotent.
 */
internal class EmailChangePoller(
    private val service: EmailChangeService,
    private val intervalMinutes: Long = 15,
) {
    private var job: Job? = null

    private val scope = pollerScope("EmailChangePoller")
    private val liveness = PollerLiveness(name = "EmailChangePoller", expectedInterval = { intervalMinutes.minutes })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "EmailChangePoller", scope = scope, liveness = liveness) { stop() }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launchPollerLoop(liveness = liveness, interval = { intervalMinutes.minutes }) { tick() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun tick() {
        runCatching { service.runDue(DbClock.nowLocalDateTime(TimeZone.UTC)) }
            .onSuccess { touched -> if (touched > 0) logger.info { "email change poller: $touched change(s) processed" } }
            .onFailure { e -> logger.error(e) { "email change poller tick failed" } }
    }
}
