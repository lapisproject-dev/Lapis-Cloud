package network.lapis.cloud.server.translation

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Daily character budget for translation calls: a sliding 24-hour window of `(instant, chars)`. A reservation is made BEFORE the model call
 * and is not given back on failure (a failing provider must not be an unbounded cost source, same stance as `AiQuestionRateLimiter`).
 *
 * Scope cut, documented: the state is per JVM and in memory -- a restart resets it, and a multi-instance deployment would multiply it.
 */
internal class TranslationDailyBudget(
    private val dailyChars: Int,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private val lock = Any()
    private val window = ArrayDeque<Pair<Instant, Int>>()
    private var used = 0L

    fun tryReserve(chars: Int): Boolean =
        synchronized(lock) {
            prune()
            if (chars < 0 || used + chars > dailyChars) return@synchronized false
            window.addLast(now() to chars)
            used += chars
            true
        }

    fun remaining(): Int =
        synchronized(lock) {
            prune()
            (dailyChars - used).coerceAtLeast(0).toInt()
        }

    private fun prune() {
        val cutoff = now() - 1.days
        while (window.isNotEmpty() && window.first().first <= cutoff) used -= window.removeFirst().second
    }
}

/**
 * Sliding one-minute window per client key (an IP string). Bounded map, opportunistic eviction (no scheduler), like `AiQuestionRateLimiter`.
 * Counts only requests that would START a translation (embed events feed, T2); a cache hit never touches it.
 */
internal class TranslationIpRateLimiter(
    private val perMinute: Int,
    private val maxTrackedKeys: Int = 100_000,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private val lock = Any()
    private val windows = HashMap<String, ArrayDeque<Instant>>()

    /** `true` and records the request if the key is below its budget. */
    fun checkAndRecord(ip: String): Boolean =
        synchronized(lock) {
            val current = now()
            val window = windows.getOrPut(ip) { ArrayDeque() }
            while (window.isNotEmpty() && window.first() <= current - WINDOW) window.removeFirst()
            if (window.size >= perMinute) return@synchronized false
            window.addLast(current)
            if (windows.size > maxTrackedKeys) evict(current)
            true
        }

    private fun evict(current: Instant) {
        windows.entries.removeAll { (_, w) -> w.isEmpty() || w.last() <= current - WINDOW }
        // Still over capacity: drop the oldest-idle keys until under the cap (a flood of distinct keys never grows the map unbounded).
        if (windows.size > maxTrackedKeys) {
            val victims = windows.entries.sortedBy { it.value.lastOrNull() ?: Instant.DISTANT_PAST }.take(windows.size - maxTrackedKeys)
            victims.forEach { windows.remove(it.key) }
        }
    }

    private companion object {
        val WINDOW: Duration = 1.minutes
    }
}

/**
 * V1.9.345 (T4) -- the extra cost bounds of the translation of PARTNER content, on top of the global daily budget and everything else the service
 * already has. A rolling 24-hour window, three limits, decided together and recorded only when ALL of them let the job through:
 *  * at most [maxJobsPerOrigin] jobs per ORIGIN host (the server that wrote the text),
 *  * at most [maxJobsPerRoot] jobs per ROOT partner (the direct partner; without it one partner would multiply the origin limit through the up to
 *    40 servers it can introduce),
 *  * the characters of partner jobs stay below [maxSharePercent] percent of the daily character budget (partner texts must not push out the
 *    translations of the own events).
 * Scope cut, documented like the other budgets: per JVM and in memory (a restart resets it), maps bounded by [maxTrackedKeys] (the oldest-idle key
 * is evicted). A reservation is not given back when the provider call fails (a failing provider must not be an unbounded cost source); it IS given back when the global budget refuses the job before any call ([releaseJob]).
 */
internal class TranslationPartnerBudget(
    private val dailyChars: Int,
    private val maxJobsPerOrigin: Int = DEFAULT_MAX_JOBS_PER_ORIGIN,
    private val maxJobsPerRoot: Int = DEFAULT_MAX_JOBS_PER_ROOT,
    private val maxSharePercent: Int = DEFAULT_MAX_SHARE_PERCENT,
    private val maxTrackedKeys: Int = MAX_TRACKED_KEYS,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private val lock = Any()
    private val perOrigin = HashMap<String, ArrayDeque<Instant>>()
    private val perRoot = HashMap<Uuid, ArrayDeque<Instant>>()
    private val charWindow = ArrayDeque<Pair<Instant, Int>>()
    private var usedChars = 0L

    fun tryReserveJob(
        originHost: String,
        rootId: Uuid,
        chars: Int,
    ): Boolean =
        synchronized(lock) {
            val current = now()
            prune(current)
            if (chars < 0 ||
                exhaustedLocked(originHost = originHost, rootId = rootId, extraChars = chars.toLong())
            ) {
                return@synchronized false
            }
            perOrigin.getOrPut(originHost) { ArrayDeque() }.addLast(current)
            perRoot.getOrPut(rootId) { ArrayDeque() }.addLast(current)
            charWindow.addLast(current to chars)
            usedChars += chars
            bound(perOrigin)
            bound(perRoot)
            true
        }

    /**
     * Gives back a reservation of [tryReserveJob] for a job that was refused by the GLOBAL budget before any model call (nothing was sent, so
     * nothing may be charged to the partner). Removes the newest matching entries; unknown entries are ignored.
     */
    fun releaseJob(
        originHost: String,
        rootId: Uuid,
        chars: Int,
    ) = synchronized(lock) {
        perOrigin[originHost]?.let { if (it.isNotEmpty()) it.removeLast() }
        perRoot[rootId]?.let { if (it.isNotEmpty()) it.removeLast() }
        val index = charWindow.indexOfLast { it.second == chars }
        if (index >= 0) {
            charWindow.removeAt(index)
            usedChars -= chars
        }
    }

    /** `true` iff one more job of this origin / root would be refused right now. No reservation. For the admin line "daily limit reached". */
    fun exhaustedFor(
        originHost: String,
        rootId: Uuid,
    ): Boolean =
        synchronized(lock) {
            prune(now())
            exhaustedLocked(originHost = originHost, rootId = rootId, extraChars = 0)
        }

    private fun exhaustedLocked(
        originHost: String,
        rootId: Uuid,
        extraChars: Long,
    ): Boolean =
        (perOrigin[originHost]?.size ?: 0) >= maxJobsPerOrigin ||
            (perRoot[rootId]?.size ?: 0) >= maxJobsPerRoot ||
            usedChars + extraChars > dailyChars.toLong() * maxSharePercent / PERCENT

    private fun prune(current: Instant) {
        val cutoff = current - 1.days
        perOrigin.values.forEach { w -> while (w.isNotEmpty() && w.first() <= cutoff) w.removeFirst() }
        perRoot.values.forEach { w -> while (w.isNotEmpty() && w.first() <= cutoff) w.removeFirst() }
        perOrigin.values.removeIf { it.isEmpty() }
        perRoot.values.removeIf { it.isEmpty() }
        while (charWindow.isNotEmpty() && charWindow.first().first <= cutoff) usedChars -= charWindow.removeFirst().second
    }

    private fun <K> bound(map: HashMap<K, ArrayDeque<Instant>>) {
        if (map.size <= maxTrackedKeys) return
        val victims = map.entries.sortedBy { it.value.lastOrNull() ?: Instant.DISTANT_PAST }.take(map.size - maxTrackedKeys)
        victims.forEach { map.remove(it.key) }
    }

    internal companion object {
        const val DEFAULT_MAX_JOBS_PER_ORIGIN = 40
        const val DEFAULT_MAX_JOBS_PER_ROOT = 80
        const val DEFAULT_MAX_SHARE_PERCENT = 50
        const val MAX_TRACKED_KEYS = 2000
        private const val PERCENT = 100L
    }
}
