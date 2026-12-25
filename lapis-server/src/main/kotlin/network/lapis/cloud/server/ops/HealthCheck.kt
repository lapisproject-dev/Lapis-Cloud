package network.lapis.cloud.server.ops

import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * V1.9.390 -- cheap database liveness probe for `/healthz`. Raw JDBC on purpose (no Exposed `transaction`, which retries up to three
 * times). At most ONE probe is in flight per instance and holds at most one pool connection and one thread: while a previous probe is still
 * running, concurrent callers wait on that same probe for the time it has left (a caller never gets a spurious `false` merely because
 * another one started the probe a moment earlier; a probe that has used up its timeout answers `false` at once). The result is cached for [cacheFor].
 */
internal class DatabaseProbe(
    private val dataSource: () -> DataSource,
    private val timeout: Duration = 2.seconds,
    private val cacheFor: Duration = 5.seconds,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : AutoCloseable {
    private val lock = Any()
    private var executor: ExecutorService? = null
    private var inFlight: Future<Boolean>? = null
    private var inFlightSince: TimeMark? = null
    private var cachedAt: TimeMark? = null
    private var cached = false
    private var lastLogged: Boolean? = null

    fun isHealthy(): Boolean {
        val future: Future<Boolean>
        val remaining: Duration
        synchronized(lock) {
            val at = cachedAt
            if (at != null && at.elapsedNow() < cacheFor) return cached
            val running = inFlight
            val since = inFlightSince
            if (running != null && !running.isDone && since != null) {
                future = running
                remaining = timeout - since.elapsedNow()
            } else {
                val exec =
                    executor ?: Executors
                        .newSingleThreadExecutor { r -> Thread(r, "lapis-healthz-db").apply { isDaemon = true } }
                        .also { executor = it }
                future = exec.submit<Boolean> { probe() }
                inFlight = future
                inFlightSince = timeSource.markNow()
                remaining = timeout
            }
        }
        var failure: String? = null
        val ok =
            try {
                future.get(maxOf(remaining.inWholeMilliseconds, 0L), TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.ExecutionException) {
                failure = (e.cause ?: e)::class.simpleName
                false
            } catch (e: java.util.concurrent.TimeoutException) {
                failure = "TimeoutException"
                false
            }
        synchronized(lock) {
            cached = ok
            cachedAt = timeSource.markNow()
            if (lastLogged != ok) {
                if (!ok) {
                    logger.warn { "health: database probe failed ($failure)" }
                } else if (lastLogged ==
                    false
                ) {
                    logger.info { "health: database probe recovered" }
                }
                lastLogged = ok
            }
        }
        return ok
    }

    private fun probe(): Boolean =
        dataSource().connection.use { c ->
            c.createStatement().use { s ->
                s.queryTimeout = 2
                s.executeQuery("SELECT 1").use { it.next() }
            }
        }

    override fun close() {
        synchronized(lock) {
            executor?.shutdownNow()
            executor = null
        }
    }
}

/** `/healthz` verdict: database reachable AND no registered poller stalled or dead. */
internal class HealthCheck(
    private val db: DatabaseProbe,
    private val pollers: () -> List<PollerLiveness>,
) {
    private val reported = java.util.concurrent.ConcurrentHashMap<String, LivenessStatus>()

    fun isHealthy(): Boolean {
        var healthy = true
        for (p in pollers()) {
            val status = p.status()
            val previous = reported.put(p.name, status)
            if (status != LivenessStatus.OK) {
                healthy = false
                if (previous != status) logger.warn { "health: poller ${p.name} $status" }
            }
        }
        if (!db.isHealthy()) healthy = false
        return healthy
    }
}
