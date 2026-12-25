package network.lapis.cloud.server.security

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * V1.9.389 (SEC-05) -- per-email login throttle as a token bucket instead of a hard 15-minute lock. Long-run it allows the same ceiling as
 * the former counter (5 attempts per 15 minutes: [capacity] tokens, one refilled every [refillEvery]), but an attacker who stops after a
 * burst locks the real owner out for at most one refill interval instead of a full window. A persistent attacker can still keep the
 * bucket empty; a device cookie would be the next step (separate wave).
 *
 * Per-JVM state, bounded by [maxTrackedKeys] (expired full buckets are swept when the map grows past it).
 */
class LoginEmailThrottle(
    private val capacity: Int = 5,
    private val refillEvery: Duration = 3.minutes,
    private val maxTrackedKeys: Int = 100_000,
    private val clock: Clock = Clock.System,
) {
    sealed interface Take {
        data object Allowed : Take

        data class Wait(
            val retryAfter: Duration,
        ) : Take
    }

    private data class Bucket(
        val tokens: Int,
        val refilledAt: Instant,
    )

    private val buckets = ConcurrentHashMap<String, Bucket>()

    private fun refilled(
        bucket: Bucket,
        now: Instant,
    ): Bucket {
        if (bucket.tokens >= capacity) return Bucket(tokens = capacity, refilledAt = now)
        val elapsed = now - bucket.refilledAt
        val gained = (elapsed / refillEvery).toInt().coerceAtLeast(0)
        if (gained <= 0) return bucket
        val tokens = (bucket.tokens + gained).coerceAtMost(capacity)
        return Bucket(tokens = tokens, refilledAt = if (tokens >= capacity) now else bucket.refilledAt + refillEvery * gained)
    }

    /** Atomically takes one token for [key]; [Take.Wait] (nothing taken) when the bucket is empty. */
    fun tryTake(key: String): Take {
        val now = clock.now()
        var result: Take = Take.Allowed
        buckets.compute(key) { _, existing ->
            val bucket = if (existing == null) Bucket(tokens = capacity, refilledAt = now) else refilled(bucket = existing, now = now)
            if (bucket.tokens <= 0) {
                val wait = (bucket.refilledAt + refillEvery) - now
                result = Take.Wait(retryAfter = if (wait.isNegative()) Duration.ZERO else wait)
                bucket
            } else {
                // The refill clock starts when the bucket first leaves "full".
                val start = if (bucket.tokens >= capacity) now else bucket.refilledAt
                Bucket(tokens = bucket.tokens - 1, refilledAt = start)
            }
        }
        if (result is Take.Allowed) sweepIfOverCapacity(now)
        return result
    }

    /** Gives back one token taken by [tryTake] (the attempt turned out not to count). */
    fun refund(key: String) {
        val now = clock.now()
        buckets.computeIfPresent(key) { _, existing ->
            val bucket = refilled(bucket = existing, now = now)
            if (bucket.tokens + 1 >= capacity) null else Bucket(tokens = bucket.tokens + 1, refilledAt = bucket.refilledAt)
        }
    }

    /** Refills [key] completely -- a successful login. */
    fun reset(key: String) {
        buckets.remove(key)
    }

    private val lastSweep = AtomicReference<Instant?>(null)

    /** Sweeps at most once per [refillEvery] so a flood of distinct keys cannot trigger an O(n) scan on every request. */
    private fun sweepIfOverCapacity(now: Instant) {
        if (buckets.size <= maxTrackedKeys) return
        val last = lastSweep.get()
        if (last != null && now - last < refillEvery) return
        if (!lastSweep.compareAndSet(last, now)) return
        buckets.entries.removeIf { (_, bucket) -> refilled(bucket = bucket, now = now).tokens >= capacity }
    }
}
