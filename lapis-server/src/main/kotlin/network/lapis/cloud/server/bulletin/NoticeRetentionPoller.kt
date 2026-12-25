package network.lapis.cloud.server.bulletin

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.gallery.AttachedImageStorage
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import kotlin.time.Duration.Companion.hours

private val logger = KotlinLogging.logger {}

/**
 * V1.9.297 -- same shape as `CarpoolRetentionPoller`: always on (no flag, no secrets), `start()`/`stop()` idempotent, [tick] never throws. Each tick
 * marks passed notices `EXPIRED` and deletes the due ones for good; the picture FILES are deleted after the database transaction committed. Logs
 * numbers only.
 */
internal class NoticeRetentionPoller(
    private val storage: AttachedImageStorage,
    private val intervalHours: Long = 24,
) {
    private var job: Job? = null

    private val scope = pollerScope("NoticeRetentionPoller")
    private val liveness = PollerLiveness(name = "NoticeRetentionPoller", expectedInterval = { intervalHours.hours })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "NoticeRetentionPoller", scope = scope, liveness = liveness) { stop() }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launchPollerLoop(liveness = liveness, interval = { intervalHours.hours }) { tick() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun tick() {
        val now = DbClock.nowLocalDateTime()
        runCatching { NoticeRetention.expireDue(now) }
            .onSuccess { expired -> if (expired > 0) logger.info { "notice retention: marked $expired notice(s) as expired" } }
            .onFailure { e -> logger.error(e) { "notice retention (expire) tick failed" } }
        runCatching {
            val keys = NoticeRetention.deleteDue(now)
            storage.deleteAfterCommit(keys)
            keys.size
        }.onSuccess { files -> if (files > 0) logger.info { "notice retention: deleted $files picture file(s)" } }
            .onFailure { e -> logger.error(e) { "notice retention (delete) tick failed" } }
    }
}
