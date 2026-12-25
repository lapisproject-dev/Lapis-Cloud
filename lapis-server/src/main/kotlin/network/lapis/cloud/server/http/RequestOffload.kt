package network.lapis.cloud.server.http

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import network.lapis.cloud.server.db.DatabaseConfig

/**
 * V1.9.392 (PERF-03 / REL-04) -- where request bodies run.
 *
 * Without this, a request handler (Kilua RPC and plain Ktor routes alike) runs on the Netty call group, one thread per core, and Ktor pins
 * every connection to ONE of those threads. The blocking `transaction {}` calls of the handlers therefore bound the whole server to
 * `availableProcessors` concurrent requests, and one slow call stalls every other connection pinned to the same thread (head of line),
 * including static files and `/healthz`. See `docs/architecture/request-path.adoc`.
 */
internal object RequestOffload {
    private const val MIN_PARALLELISM = 16
    private const val MAX_PARALLELISM = 256

    /** Bound of concurrently running request bodies: 2 x pool size, at least 16, at most 256. */
    internal fun parallelismFor(poolSize: Int): Int = (2 * poolSize.coerceIn(0, MAX_PARALLELISM)).coerceIn(MIN_PARALLELISM, MAX_PARALLELISM)

    /**
     * One per JVM (a view of `Dispatchers.IO`, nothing to close), elastic beyond the 64 threads of `Dispatchers.IO` and therefore not in
     * competition with the background pollers. Lazy: it needs the connected database for the pool size.
     */
    internal val dispatcher: CoroutineDispatcher by lazy {
        Dispatchers.IO.limitedParallelism(parallelismFor(DatabaseConfig.poolSize()))
    }
}

/**
 * Moves the whole rest of the call pipeline (plugins, authentication, routing, Kilua RPC, SSE) off the Netty call thread onto [dispatcher].
 *
 * Order matters: install AFTER `installRpcErrorSanitizer()`. Inside the `Setup` phase this interceptor then runs within the sanitizer's
 * `withContext(DbFailureContext)` and inherits that thread context element across the thread switch. Interceptors installed in `Setup` before
 * it (the forwarded-header and security-header plugins) still run on the call thread and must not block.
 */
internal fun Application.installRequestOffload(dispatcher: CoroutineDispatcher = RequestOffload.dispatcher) {
    intercept(ApplicationCallPipeline.Setup) { withContext(dispatcher) { proceed() } }
}
