package network.lapis.cloud.server.encounter

import kotlin.uuid.Uuid

/**
 * V1.9.363 -- exponential backoff with jitter for the proximity coordinator's LiveKit calls. Memory only, no logger, no suspend call: the
 * clock and the jitter are injected so a test can drive it deterministically.
 *
 * Wait = `min(cap, base * 2^(n-1))` * (1 +- 0.2): a normal failure starts at 400 ms and is capped at 10 s, a 429 starts at 1 s and is capped at
 * 30 s. A `Retry-After` from LiveKit wins when it is longer (itself capped at the rate-limited cap). The exponent is capped, nothing overflows.
 */
class EncounterProximityBackoff(
    private val monoMs: () -> Long,
    private val jitter: () -> Double = { kotlin.random.Random.nextDouble() },
) {
    /** `listener == null` is the session level (listing, rate limit); otherwise one connected listener. */
    data class Key(
        val session: Uuid,
        val listener: String?,
    )

    private class Entry(
        var failures: Int,
        var since: Long,
        var until: Long,
    )

    private val lock = Any()
    private val entries = HashMap<Key, Entry>()

    /** `true` if [key] is not (any longer) waiting. */
    fun ready(key: Key): Boolean = synchronized(lock) { entries[key]?.let { monoMs() >= it.until } ?: true }

    /** Records a failure and returns the wait in milliseconds. */
    fun onFailure(
        key: Key,
        rateLimited: Boolean,
        retryAfterMs: Long?,
    ): Long =
        synchronized(lock) {
            val now = monoMs()
            val entry = entries.getOrPut(key) { Entry(failures = 0, since = now, until = now) }
            entry.failures++
            val base = if (rateLimited) RATE_LIMITED_BASE_MS else BASE_MS
            val cap = if (rateLimited) RATE_LIMITED_CAP_MS else CAP_MS
            val exponent = (entry.failures - 1).coerceIn(0, MAX_EXPONENT)
            val raw = minOf(cap.toDouble(), base.toDouble() * (1L shl exponent).toDouble())
            val factor = 1.0 + JITTER_FRACTION * (2.0 * jitter().coerceIn(0.0, 1.0) - 1.0)
            var wait = (raw * factor).toLong()
            if (retryAfterMs != null) wait = minOf(maxOf(wait, retryAfterMs), RATE_LIMITED_CAP_MS)
            entry.until = now + wait
            wait
        }

    fun onSuccess(key: Key) {
        synchronized(lock) { entries.remove(key) }
    }

    fun consecutiveFailures(key: Key): Int = synchronized(lock) { entries[key]?.failures ?: 0 }

    /** The monotonic time of the first failure of the current streak, or `null`. */
    fun failingSinceMs(key: Key): Long? = synchronized(lock) { entries[key]?.since }

    fun forget(session: Uuid) {
        synchronized(lock) { entries.keys.removeAll { it.session == session } }
    }

    fun forgetListener(
        session: Uuid,
        listener: String,
    ) {
        synchronized(lock) { entries.remove(Key(session = session, listener = listener)) }
    }

    companion object {
        const val BASE_MS = 400L
        const val CAP_MS = 10_000L
        const val RATE_LIMITED_BASE_MS = 1_000L
        const val RATE_LIMITED_CAP_MS = 30_000L
        const val JITTER_FRACTION = 0.2
        private const val MAX_EXPONENT = 16
    }
}
