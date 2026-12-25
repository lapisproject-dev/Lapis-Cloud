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
 * Welle V1.9.57 -- expires overdue privileged-action requests (PENDING past the approval window, APPROVED_WAITING past the
 * execute window) and purges old resolved rows (see [PrivilegedActionService.runDue]). Same shape as [EmailChangePoller]:
 * always on (no feature flag, no external secret), `start()`/`stop()` idempotent, [tick] exception-safe. Every due row is
 * handled in its own transaction under the member and account locks and an open-status guard, so a repeated or concurrent run
 * is idempotent. The service additionally finishes a lapsed request lazily whenever it is touched, so nothing depends on this
 * timer for correctness.
 */
internal class PrivilegedActionPoller(
    private val service: PrivilegedActionService,
    private val intervalMinutes: Long = 15,
) {
    private var job: Job? = null

    private val scope = pollerScope("PrivilegedActionPoller")
    private val liveness = PollerLiveness(name = "PrivilegedActionPoller", expectedInterval = { intervalMinutes.minutes })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "PrivilegedActionPoller", scope = scope, liveness = liveness) { stop() }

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
            .onSuccess { touched -> if (touched > 0) logger.info { "privileged action poller: $touched request(s) processed" } }
            .onFailure { e -> logger.error(e) { "privileged action poller tick failed" } }
    }
}
