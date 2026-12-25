package network.lapis.cloud.server.mail.newsletter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import java.io.File
import kotlin.time.Duration.Companion.hours

private val logger = KotlinLogging.logger {}

/** Same lifecycle shape as `CarpoolRetentionPoller`: always on, idempotent `start()`/`stop()`, exception-safe [tick]. */
internal class MailingTrackingRetentionPoller(
    private val intervalHours: Long = 24,
    /** V1.9.232 -- where attachment files live; `null` skips the attachment retention (tracking retention is unaffected). */
    private val attachmentStorageRoot: File? = null,
) {
    private var job: Job? = null

    private val scope = pollerScope("MailingTrackingRetentionPoller")
    private val liveness = PollerLiveness(name = "MailingTrackingRetentionPoller", expectedInterval = { intervalHours.hours })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "MailingTrackingRetentionPoller", scope = scope, liveness = liveness) { stop() }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launchPollerLoop(liveness = liveness, interval = { intervalHours.hours }) { tick() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun tick() {
        attachmentStorageRoot?.let { root ->
            runCatching {
                var total = 0
                var batch: Int
                do {
                    batch =
                        MailingAttachmentRetention.purgeDue(now = DbClock.nowLocalDateTime(), storageRoot = root, batchSize = BATCH_SIZE)
                    total += batch
                } while (batch >= BATCH_SIZE && total < MAX_PER_TICK)
                total
            }.onSuccess { purged -> if (purged > 0) logger.info { "mailing attachment retention: removed $purged file(s)" } }
                .onFailure { e -> logger.error(e) { "mailing attachment retention tick failed" } }
        }
        runCatching {
            var total = 0
            var batch: Int
            do {
                batch = MailingTrackingRetention.purgeDue(now = DbClock.nowLocalDateTime())
                total += batch
            } while (batch >= BATCH_SIZE && total < MAX_PER_TICK)
            total
        }.onSuccess { purged -> if (purged > 0) logger.info { "mailing tracking retention: cleaned $purged delivery row(s)" } }
            .onFailure { e -> logger.error(e) { "mailing tracking retention tick failed" } }
    }

    private companion object {
        const val BATCH_SIZE = 200
        const val MAX_PER_TICK = 20_000
    }
}
