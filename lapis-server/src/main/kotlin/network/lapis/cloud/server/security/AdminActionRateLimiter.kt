package network.lapis.cloud.server.security

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * V1.9.403 -- an in-memory sliding window per (action, administrator), for administrator actions that reach out to other servers. A restart
 * forgets the windows, which is harmless for a brake of this kind. The map is capped at [maxEntries]; empty windows are swept when it is full.
 */
internal class AdminActionRateLimiter(
    private val limit: Int,
    private val window: Duration,
    private val clock: Clock = Clock.System,
    private val maxEntries: Int = 10_000,
) {
    private val lock = Any()
    private val windows = HashMap<Pair<String, Uuid>, ArrayDeque<Instant>>()

    fun tryAcquire(
        action: String,
        memberId: Uuid,
    ): Boolean =
        synchronized(lock) {
            val now = clock.now()
            val cutoff = now - window
            val key = action to memberId
            if (key !in windows && windows.size >= maxEntries) {
                windows.values.forEach { prune(calls = it, cutoff = cutoff) }
                windows.entries.removeIf { it.value.isEmpty() }
                if (windows.size >= maxEntries) return@synchronized false
            }
            val calls = windows.getOrPut(key) { ArrayDeque() }
            prune(calls = calls, cutoff = cutoff)
            if (calls.size >= limit) return@synchronized false
            calls.addLast(now)
            true
        }

    private fun prune(
        calls: ArrayDeque<Instant>,
        cutoff: Instant,
    ) {
        while (calls.isNotEmpty() && calls.first() <= cutoff) calls.removeFirst()
    }

    companion object {
        /** 20 connection requests per hour and administrator. */
        val federationFollow = AdminActionRateLimiter(limit = 20, window = 1.hours)

        /** 10 trust chain checks per minute and administrator. */
        val trustChain = AdminActionRateLimiter(limit = 10, window = 1.minutes)
    }
}
