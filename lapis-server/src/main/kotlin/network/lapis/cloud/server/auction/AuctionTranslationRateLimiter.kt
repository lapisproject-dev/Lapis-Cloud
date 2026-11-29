package network.lapis.cloud.server.auction

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * V1.9.348 (T5b) -- thirty list calls per member and hour that may start NEW auction translation jobs (one token per call; a call starts at most
 * `MAX_NEW_JOBS_PER_CALL` jobs), on top of the global budgets of the translation service. Same numbers as the carpool bucket, but a bucket of its
 * own (key `auction:<memberId>`). In-memory, sliding window, bounded map with opportunistic eviction; state is per JVM instance. One instance per
 * process (the service is constructed per request): created in `Application.module`.
 */
internal class AuctionTranslationRateLimiter(
    private val limit: Int = 30,
    private val window: Duration = 1.hours,
    private val maxTrackedKeys: Int = 50_000,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private val lock = Any()
    private val windows = HashMap<String, ArrayDeque<Instant>>()

    /** `true` and the call is counted, or `false` when the limit is reached (nothing is counted then). */
    fun tryAcquire(memberId: Uuid): Boolean =
        synchronized(lock) {
            val current = now()
            val timestamps = windows.getOrPut("auction:$memberId") { ArrayDeque() }
            prune(stamps = timestamps, cutoff = current - window)
            if (timestamps.size >= limit) return@synchronized false
            timestamps.addLast(current)
            if (windows.size > maxTrackedKeys) {
                windows.entries.removeIf { (_, stamps) ->
                    prune(stamps = stamps, cutoff = current - window)
                    stamps.isEmpty()
                }
            }
            true
        }

    private fun prune(
        stamps: ArrayDeque<Instant>,
        cutoff: Instant,
    ) {
        while (stamps.isNotEmpty() && stamps.first() <= cutoff) stamps.removeFirst()
    }
}
