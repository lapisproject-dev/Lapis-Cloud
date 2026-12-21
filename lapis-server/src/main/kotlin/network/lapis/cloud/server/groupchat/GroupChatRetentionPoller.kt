package network.lapis.cloud.server.groupchat

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import network.lapis.cloud.server.db.DbClock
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

    fun start() {
        if (job?.isActive == true) return
        job =
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                while (isActive) {
                    tick()
                    delay(intervalHours.hours)
                }
            }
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
