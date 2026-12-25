package network.lapis.cloud.server.security

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * V1.9.389 (SEC-05) -- bounds the number of concurrent bcrypt verifications so a distributed login flood cannot pin every core. Waiting
 * longer than [acquireTimeout] yields `null` (the route answers `503` with `Retry-After`). The work runs on [Dispatchers.Default] so a
 * blocked permit never ties up a Netty event-loop thread; cancellation releases the permit ([withPermit] is cancellation-safe).
 */
class BcryptGate(
    permits: Int = maxOf(2, Runtime.getRuntime().availableProcessors() / 2),
    private val acquireTimeout: Duration = 5.seconds,
) {
    private val semaphore = Semaphore(permits)

    suspend fun <T : Any> withPermitOrNull(block: () -> T): T? {
        // The timeout may fire after acquire() returned but before the block completes, making withTimeoutOrNull yield null while the
        // permit is held. Track the acquisition explicitly so such a permit is released instead of leaked.
        var acquired = false
        withTimeoutOrNull(acquireTimeout) {
            semaphore.acquire()
            acquired = true
        }
        if (!acquired) return null
        try {
            return withContext(Dispatchers.Default) { block() }
        } finally {
            semaphore.release()
        }
    }
}
