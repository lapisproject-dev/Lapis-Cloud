package network.lapis.cloud.server.encounter

import java.util.concurrent.atomic.AtomicLong

/**
 * Welle V1.9.366 -- the ONLY statistics of knocking: four anonymous counters. No ids, no tables, no times. Memory only, never audited;
 * logged at most as one INFO line per 30 minutes by the poller.
 */
open class EncounterKnockStats {
    private val requested = AtomicLong()
    private val granted = AtomicLong()
    private val closed = AtomicLong()
    private val rateLimited = AtomicLong()

    data class Snapshot(
        val knocksRequested: Long,
        val knocksGranted: Long,
        val knocksClosed: Long,
        val knocksRateLimited: Long,
    ) {
        fun isEmpty(): Boolean = knocksRequested == 0L && knocksGranted == 0L && knocksClosed == 0L && knocksRateLimited == 0L
    }

    fun knockRequested() {
        requested.incrementAndGet()
    }

    fun knockGranted() {
        granted.incrementAndGet()
    }

    fun knockClosed() {
        closed.incrementAndGet()
    }

    fun knockRateLimited() {
        rateLimited.incrementAndGet()
    }

    fun snapshot(): Snapshot =
        Snapshot(
            knocksRequested = requested.get(),
            knocksGranted = granted.get(),
            knocksClosed = closed.get(),
            knocksRateLimited = rateLimited.get(),
        )
}
