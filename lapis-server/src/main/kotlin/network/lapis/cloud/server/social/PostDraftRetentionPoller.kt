package network.lapis.cloud.server.social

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
 * Welle V1.8.2b (MINOR-3) -- thin, always-active poller (no feature flag, no external secrets),
 * 1:1 [network.lapis.cloud.server.contribution.ContributionReliefRedactionPoller]'s own pattern:
 * one coroutine, `while (isActive) { tick(); delay(interval) }`, `start()`/`stop()` idempotent,
 * [tick] `public` and exception-safe (a single failing run never kills the coroutine). Tests call
 * [PostDraftRetention.deleteDueRows] directly, never this poller, for the same "no timing
 * flakiness" reason that class' own KDoc gives.
 *
 * **Always started, independent of `McpConfig`** -- deliberately NOT gated behind
 * `mcpConfig.isOperational`/`isWriteOperational`: existing drafts keep existing (and keep needing
 * cleanup) even after an operator switches MCP itself off, see `PostDraftRetention` class KDoc.
 */
internal class PostDraftRetentionPoller(
    private val intervalHours: Long = 24,
) {
    private var job: Job? = null

    private val scope = pollerScope("PostDraftRetentionPoller")
    private val liveness = PollerLiveness(name = "PostDraftRetentionPoller", expectedInterval = { intervalHours.hours })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "PostDraftRetentionPoller", scope = scope, liveness = liveness) { stop() }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launchPollerLoop(liveness = liveness, interval = { intervalHours.hours }) { tick() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    fun tick() {
        runCatching { PostDraftRetention.deleteDueRows(DbClock.nowLocalDateTime()) }
            .onSuccess { (discarded, released) ->
                if (discarded > 0 || released > 0) {
                    logger.info { "mcp post draft retention: deleted $discarded discarded, $released released draft row(s)" }
                }
            }.onFailure { e -> logger.error(e) { "mcp post draft retention tick failed" } }
    }
}
