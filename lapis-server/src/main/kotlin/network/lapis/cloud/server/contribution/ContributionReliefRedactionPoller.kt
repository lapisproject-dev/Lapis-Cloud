package network.lapis.cloud.server.contribution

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
 * Welle V1.4.10 "Beitragsvergünstigungen" -- dünner, immer aktiver Poller (kein Feature-Flag,
 * keine externen Secrets nötig) nach dem Muster von `network.lapis.cloud.server.webhook
 * .WebhookDeliveryPoller`: EINE Coroutine, `while (isActive) { tick(); delay(interval) }`,
 * `start()`/`stop()` idempotent. [tick] ist `public` und exception-sicher (ein einzelner
 * fehlschlagender Lauf beendet die Coroutine nicht) -- Tests rufen ausschließlich
 * [ContributionReliefRedaction.redactDueReasonTexts] direkt auf, nie diesen Poller (keine
 * Timing-Flakiness).
 */
class ContributionReliefRedactionPoller(
    private val intervalHours: Long = 24,
) {
    private var job: Job? = null

    private val scope = pollerScope("ContributionReliefRedactionPoller")
    private val liveness = PollerLiveness(name = "ContributionReliefRedactionPoller", expectedInterval = { intervalHours.hours })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "ContributionReliefRedactionPoller", scope = scope, liveness = liveness) { stop() }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launchPollerLoop(liveness = liveness, interval = { intervalHours.hours }) { tick() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun tick() {
        runCatching { ContributionReliefRedaction.redactDueReasonTexts(DbClock.nowLocalDateTime()) }
            .onSuccess { count -> if (count > 0) logger.info { "contribution relief redaction: redacted $count reason_text value(s)" } }
            .onFailure { e -> logger.error(e) { "contribution relief redaction tick failed" } }
    }
}
