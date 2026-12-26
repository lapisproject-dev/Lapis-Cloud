package network.lapis.cloud.server.ops

import kotlinx.coroutines.delay
import network.lapis.cloud.shared.rpc.ServiceBusyException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Another restore is running, or background work did not finish in time. Nothing has been written when this is thrown. */
class RestoreBusyException(
    message: String,
) : RuntimeException(message)

/**
 * V1.9.395 -- the process-wide gate that keeps background writers out of an organisation restore.
 *
 * Two phases while closed. DRAINING: no NEW background work starts ([tryEnterBackground] is `false`), work already in flight runs to its end
 * and may still write audit entries. EXCLUSIVE (drain finished): the block of [runExclusive] runs, and [requireWritesAllowed] refuses every
 * audited write of any other thread.
 *
 * Process-local: it protects a single server instance only.
 */
class MaintenanceGate(
    private val drainTimeout: Duration = 60.seconds,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val closed = AtomicBoolean(false)
    private val inFlight = AtomicInteger(0)

    @Volatile
    private var exclusive = false
    private val owner = ThreadLocal<Boolean>()

    val isClosed: Boolean get() = closed.get()

    /** `false` while closed; otherwise counts one unit of background work, which the caller ends with [exitBackground]. */
    fun tryEnterBackground(): Boolean {
        if (closed.get()) return false
        inFlight.incrementAndGet()
        // Re-check after the increment: a close between the first check and the increment must not be missed.
        if (closed.get()) {
            inFlight.decrementAndGet()
            return false
        }
        return true
    }

    fun exitBackground() {
        inFlight.decrementAndGet()
    }

    /** For long-lived background loops without a periodic tick: waits until the gate is open, then runs [block] as background work. */
    suspend fun <T> awaitBackground(block: suspend () -> T): T {
        while (!tryEnterBackground()) delay(AWAIT_POLL_MILLIS)
        try {
            return block()
        } finally {
            exitBackground()
        }
    }

    /**
     * Closes the gate, waits until no background work is in flight and runs [block] on the calling thread (which stays allowed to write).
     * Throws [RestoreBusyException] BEFORE [block] if the gate is already closed or the drain takes longer than [drainTimeout].
     * [block] is deliberately not suspending: the owner is a thread.
     */
    fun <T> runExclusive(
        name: String,
        block: () -> T,
    ): T {
        if (!closed.compareAndSet(false, true)) throw RestoreBusyException("$name: another restore is already running")
        try {
            val started = timeSource.markNow()
            while (inFlight.get() > 0) {
                if (started.elapsedNow() >= drainTimeout) {
                    throw RestoreBusyException("$name: background work did not finish within $drainTimeout, please retry")
                }
                Thread.sleep(DRAIN_POLL_MILLIS)
            }
            owner.set(true)
            exclusive = true
            return block()
        } finally {
            exclusive = false
            owner.remove()
            closed.set(false)
        }
    }

    fun isOwnerThread(): Boolean = owner.get() == true

    /** Refuses a write of any thread but the owner while the exclusive phase runs (typed: the client shows "server busy"). */
    fun requireWritesAllowed() {
        if (exclusive && !isOwnerThread()) throw ServiceBusyException("A restore is running, please retry shortly.")
    }

    companion object {
        private const val DRAIN_POLL_MILLIS = 10L
        private const val AWAIT_POLL_MILLIS = 100L
        val shared = MaintenanceGate()
    }
}
