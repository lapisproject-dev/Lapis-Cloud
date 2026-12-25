package network.lapis.cloud.server.messaging

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import network.lapis.cloud.server.groupchat.GroupChatSwitch
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.server.security.SessionStore
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val TASK_NAME = "MessagingStreamRevalidator"

/** How much older than one interval the last successful sweep may be before the streams check for themselves again. */
private val FRESH_SLACK = 5.seconds

/**
 * V1.9.392 (PERF-13) -- revalidates ALL open live-signal streams once per [interval] with one query, instead of one query per stream and
 * heartbeat. A stream whose session no longer authenticates (expired, revoked, deleted) or whose member is no longer ACTIVE is closed
 * through the hub; a switched-off feature closes every stream. The bound stays what it was: at most one [interval] plus the query time.
 *
 * Failure policy: a sweep that fails closes every stream (fail closed; clients reconnect and are checked again at the door). If the loop
 * stops running altogether, [isFresh] turns false and every stream falls back to its own check ([registerMessagingEventRoutes]).
 *
 * Holds only token HASHES and never logs them (the loop logs the exception class name only).
 */
internal class MessagingStreamRevalidator(
    private val hub: MessagingEventHub,
    val interval: Duration = MESSAGING_HEARTBEAT,
    private val verdict: (Set<String>) -> Verdict = ::loadVerdict,
    private val nanoTime: () -> Long = System::nanoTime,
    private val scope: CoroutineScope = pollerScope(TASK_NAME),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** What the database says about a set of session token hashes. */
    data class Verdict(
        val switchOn: Boolean,
        val allowed: Set<String>,
    )

    @Volatile
    private var lastSuccessNanos: Long? = null

    private var job: Job? = null
    val liveness = PollerLiveness(name = TASK_NAME, expectedInterval = { interval })
    val managed: ManagedBackgroundTask = ManagedPoller(taskName = TASK_NAME, scope = scope, liveness = liveness) { stop() }

    fun start(): Job {
        job?.takeIf { it.isActive }?.let { return it }
        return scope
            .launchPollerLoop(liveness = liveness, interval = { interval }, delayFirst = true) { sweepOnce() }
            .also { job = it }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** One sweep. No open stream means no database access. Throws what the check threw, after closing every stream. */
    suspend fun sweepOnce() {
        val hashes = hub.openSessionHashes()
        if (hashes.isNotEmpty()) {
            val result =
                try {
                    withContext(ioDispatcher) { verdict(hashes) }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    hub.closeAll()
                    throw t
                }
            if (result.switchOn) {
                (hashes - result.allowed).forEach(hub::closeSession)
            } else {
                hub.closeAll()
            }
        }
        lastSuccessNanos = nanoTime()
    }

    /** `true` while a successful sweep is recent enough to rely on. */
    fun isFresh(): Boolean {
        val last = lastSuccessNanos ?: return false
        return nanoTime() - last <= (interval + FRESH_SLACK).inWholeNanoseconds
    }
}

/** The switch and the sessions, read in one transaction. */
internal fun loadVerdict(hashes: Set<String>): MessagingStreamRevalidator.Verdict =
    transaction {
        MessagingStreamRevalidator.Verdict(
            switchOn = GroupChatSwitch.load(),
            allowed = SessionStore.activeMemberSessionHashesReadOnly(hashes),
        )
    }
