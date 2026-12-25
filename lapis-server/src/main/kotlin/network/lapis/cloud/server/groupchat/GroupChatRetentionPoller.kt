package network.lapis.cloud.server.groupchat

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import kotlin.time.Duration.Companion.hours

private val logger = KotlinLogging.logger {}

/**
 * V1.9.380 -- same shape as `NoticeRetentionPoller`: always on (no flag, no secrets), `start()`/`stop()` idempotent, [tick] never throws. Each
 * tick purges the groups that have been dissolved for 30 days. Logs numbers only.
 */
internal class GroupChatRetentionPoller(
    private val intervalHours: Long = 24,
) {
    private var job: Job? = null

    private val scope = pollerScope("GroupChatRetentionPoller")
    private val liveness = PollerLiveness(name = "GroupChatRetentionPoller", expectedInterval = { intervalHours.hours })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "GroupChatRetentionPoller", scope = scope, liveness = liveness) { stop() }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launchPollerLoop(liveness = liveness, interval = { intervalHours.hours }) { tick() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun tick() {
        runCatching { GroupChatRetention.purgeDue(now = DbClock.nowLocalDateTime()) }
            .onSuccess { purged -> if (purged > 0) logger.info { "group chat retention: purged $purged dissolved group(s)" } }
            .onFailure { e -> logger.error(e) { "group chat retention tick failed" } }
    }
}
