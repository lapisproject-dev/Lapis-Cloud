package network.lapis.cloud.server.encounter

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * V1.9.363 -- aggregated counters of the proximity coordinator, memory only. Deliberately nothing but numbers: no person, no room, no position
 * (Art. 9 GDPR). A window is read and reset by [snapshotAndReset]; the totals since the start stay readable with [totals].
 */
class EncounterProximityStats {
    private class Counters {
        val subscribeCalls = AtomicLong()
        val unsubscribeCalls = AtomicLong()
        val failedCalls = AtomicLong()
        val rateLimited = AtomicLong()
        val backoffs = AtomicLong()
        val forcedRemovals = AtomicLong()
        val ineligibleRemovals = AtomicLong()
        val listingFailures = AtomicLong()
        val budgetExhausted = AtomicLong()
        val autoDeactivations = AtomicLong()
        val maxTickMs = AtomicLong()
    }

    /** Plain numbers only. */
    data class Snapshot(
        val subscribeCalls: Long,
        val unsubscribeCalls: Long,
        val failedCalls: Long,
        val rateLimited: Long,
        val backoffs: Long,
        val forcedRemovals: Long,
        val ineligibleRemovals: Long,
        val listingFailures: Long,
        val budgetExhausted: Long,
        val autoDeactivations: Long,
        val maxTickMs: Long,
        val activeSessions: Int,
        val listeners: Int,
        val believedSubscriptions: Int,
    ) {
        val activity: Long
            get() {
                val calls = subscribeCalls + unsubscribeCalls + failedCalls + rateLimited + backoffs
                val others = forcedRemovals + ineligibleRemovals + listingFailures + budgetExhausted + autoDeactivations
                return calls + others
            }
    }

    private val window = Counters()
    private val total = Counters()
    private val sessions = AtomicInteger()
    private val listenerCount = AtomicInteger()
    private val subscriptions = AtomicInteger()

    private inline fun bump(f: Counters.() -> AtomicLong) {
        window.f().incrementAndGet()
        total.f().incrementAndGet()
    }

    fun subscriptionCall(subscribe: Boolean) {
        if (subscribe) bump { subscribeCalls } else bump { unsubscribeCalls }
    }

    fun subscriptionFailure() = bump { failedCalls }

    fun rateLimited() = bump { rateLimited }

    fun backoff() = bump { backoffs }

    fun forcedRemoval() = bump { forcedRemovals }

    fun ineligibleRemoval() = bump { ineligibleRemovals }

    fun listingFailure() = bump { listingFailures }

    fun budgetExhausted() = bump { budgetExhausted }

    fun autoDeactivated() = bump { autoDeactivations }

    fun tickDuration(ms: Long) {
        window.maxTickMs.accumulateAndGet(ms, ::maxOf)
        total.maxTickMs.accumulateAndGet(ms, ::maxOf)
    }

    fun gauges(
        activeSessions: Int,
        listeners: Int,
        believedSubscriptions: Int,
    ) {
        sessions.set(activeSessions)
        listenerCount.set(listeners)
        subscriptions.set(believedSubscriptions)
    }

    private fun Counters.snapshot() =
        Snapshot(
            subscribeCalls = subscribeCalls.get(),
            unsubscribeCalls = unsubscribeCalls.get(),
            failedCalls = failedCalls.get(),
            rateLimited = rateLimited.get(),
            backoffs = backoffs.get(),
            forcedRemovals = forcedRemovals.get(),
            ineligibleRemovals = ineligibleRemovals.get(),
            listingFailures = listingFailures.get(),
            budgetExhausted = budgetExhausted.get(),
            autoDeactivations = autoDeactivations.get(),
            maxTickMs = maxTickMs.get(),
            activeSessions = sessions.get(),
            listeners = listenerCount.get(),
            believedSubscriptions = subscriptions.get(),
        )

    /** Reads the current window and starts a new one (the totals keep counting). */
    fun snapshotAndReset(): Snapshot {
        val s =
            Snapshot(
                subscribeCalls = window.subscribeCalls.getAndSet(0),
                unsubscribeCalls = window.unsubscribeCalls.getAndSet(0),
                failedCalls = window.failedCalls.getAndSet(0),
                rateLimited = window.rateLimited.getAndSet(0),
                backoffs = window.backoffs.getAndSet(0),
                forcedRemovals = window.forcedRemovals.getAndSet(0),
                ineligibleRemovals = window.ineligibleRemovals.getAndSet(0),
                listingFailures = window.listingFailures.getAndSet(0),
                budgetExhausted = window.budgetExhausted.getAndSet(0),
                autoDeactivations = window.autoDeactivations.getAndSet(0),
                maxTickMs = window.maxTickMs.getAndSet(0),
                activeSessions = sessions.get(),
                listeners = listenerCount.get(),
                believedSubscriptions = subscriptions.get(),
            )
        return s
    }

    fun totals(): Snapshot = total.snapshot()
}
