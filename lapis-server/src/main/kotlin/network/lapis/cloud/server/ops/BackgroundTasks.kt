package network.lapis.cloud.server.ops

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** A background component the shutdown coordinator can stop and wait for. */
internal interface ManagedBackgroundTask {
    val taskName: String

    /** `null` = no stall detection (event-driven loops). */
    val liveness: PollerLiveness?

    /** Every liveness this task reports to `/healthz` (a task with more than one loop lists them all). */
    val allLiveness: List<PollerLiveness> get() = listOfNotNull(liveness)

    /** Existing semantics: cancel, non-blocking, idempotent. */
    fun stop()

    /** Waits until the loop/worker coroutines have actually ended. */
    suspend fun awaitTermination()
}

/** Default [ManagedBackgroundTask] over a poller's own scope: [stopAction] is the poller's `stop()`, the join waits for the scope's children. */
internal class ManagedPoller(
    override val taskName: String,
    private val scope: CoroutineScope,
    override val liveness: PollerLiveness?,
    private val extraLiveness: List<PollerLiveness> = emptyList(),
    private val stopAction: () -> Unit,
) : ManagedBackgroundTask {
    override val allLiveness: List<PollerLiveness> get() = listOfNotNull(liveness) + extraLiveness

    override fun stop() {
        stopAction()
        liveness?.markStopped()
        extraLiveness.forEach { it.markStopped() }
    }

    override suspend fun awaitTermination() {
        scope.coroutineContext[Job]
            ?.children
            ?.toList()
            ?.joinAll()
    }
}

data class StopReport(
    val notFinishedInTime: List<String>,
)

internal val BackgroundTasksKey = AttributeKey<BackgroundTasks>("lapis.backgroundTasks")

/**
 * V1.9.390 -- orders the shutdown of everything that runs in the background: phase 1 stops and joins all pollers (in parallel, bounded),
 * phase 2 drains queues (mail), phase 3 closes transports and executors. Idempotent. Pollers are registered where they are started, so a
 * disabled feature never appears as stalled in `/healthz`.
 */
internal class BackgroundTasks(
    private val pollerJoinLimit: Duration = 10.seconds,
    // Must stay clearly above the limits the registered drains give themselves (mail: 8 s), otherwise this outer timeout fires first.
    private val drainLimit: Duration = 9.seconds,
) {
    private val lock = Any()
    private val tasks = mutableListOf<ManagedBackgroundTask>()
    private val drains = mutableListOf<Pair<String, suspend () -> Unit>>()
    private val afterStops = mutableListOf<Pair<String, () -> Unit>>()
    private var stopped = false

    fun register(task: ManagedBackgroundTask) = synchronized(lock) { tasks += task }

    fun registerDrain(
        name: String,
        drain: suspend () -> Unit,
    ) = synchronized(lock) { drains += name to drain }

    fun afterStop(
        name: String,
        action: () -> Unit,
    ) = synchronized(lock) { afterStops += name to action }

    fun liveness(): List<PollerLiveness> = synchronized(lock) { tasks.flatMap { it.allLiveness } }

    fun stopAll(): StopReport {
        val (taskSnapshot, drainSnapshot, afterSnapshot) =
            synchronized(lock) {
                if (stopped) return StopReport(emptyList())
                stopped = true
                Triple(tasks.toList(), drains.toList(), afterStops.toList())
            }
        val late = mutableListOf<String>()
        for (t in taskSnapshot) runCatching { t.stop() }
        val joined =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<String>()
        runBlocking {
            withTimeoutOrNull(pollerJoinLimit) {
                taskSnapshot
                    .map { t ->
                        async {
                            try {
                                t.awaitTermination()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                // a failing join must not keep the others waiting
                            }
                            joined += t.taskName
                        }
                    }.awaitAll()
            }
        }
        for (t in taskSnapshot) if (t.taskName !in joined) late += t.taskName
        for ((name, drain) in drainSnapshot) {
            val done =
                runBlocking {
                    withTimeoutOrNull(drainLimit) {
                        try {
                            drain()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logger.warn { "shutdown: drain $name failed (${t::class.simpleName})" }
                        }
                        true
                    }
                }
            if (done == null) late += name
        }
        for ((name, action) in afterSnapshot) {
            runCatching { action() }.onFailure { logger.warn { "shutdown: $name close failed (${it::class.simpleName})" } }
        }
        if (late.isNotEmpty()) logger.warn { "shutdown: not finished in time: ${late.joinToString()}" }
        return StopReport(late)
    }
}
