package network.lapis.cloud.server.messaging

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

internal const val MAX_STREAMS_PER_MEMBER = 5
internal const val MAX_STREAMS_TOTAL = 2_000
private const val NEVER_STARTED_AFTER_NANOS = 60_000_000_000L

/**
 * V1.9.382 -- the in-process registry of the open live-signal streams (single server instance; see `docs/architecture/group-chat.adoc`,
 * "Single-server limit"). It holds only the member id and the HASH of the session token (never the raw token) and never logs an id.
 *
 * [notifyMembers] only does `trySend` into a conflated channel: it never blocks and never touches the database (it runs in an after-commit hook).
 */
internal class MessagingEventHub(
    private val maxStreamsPerMember: Int = MAX_STREAMS_PER_MEMBER,
    private val maxStreamsTotal: Int = MAX_STREAMS_TOTAL,
) {
    internal class Stream internal constructor(
        val memberId: Uuid,
        val sessionTokenHash: String,
    ) {
        /** Conflated: any number of signals while the client is busy collapse into one. */
        val signals: Channel<Unit> = Channel(Channel.CONFLATED)
        val closed: CompletableDeferred<Unit> = CompletableDeferred()

        internal val openedAtNanos: Long = System.nanoTime()

        /** Set by the stream loop once it runs; a stream that never starts is evicted by [tryOpen] (see [NEVER_STARTED_AFTER_NANOS]). */
        @Volatile
        internal var started: Boolean = false
    }

    sealed interface OpenResult {
        data class Opened(
            val stream: Stream,
        ) : OpenResult

        data object PerMemberLimit : OpenResult

        data object GlobalLimit : OpenResult
    }

    private val streams = ConcurrentHashMap<Uuid, MutableSet<Stream>>()
    private val total = AtomicInteger(0)

    /** Atomic per member (`compute`); the global cap is reserved first and handed back on refusal. */
    fun tryOpen(
        memberId: Uuid,
        sessionTokenHash: String,
    ): OpenResult {
        evictNeverStarted(memberId)
        if (total.incrementAndGet() > maxStreamsTotal) {
            total.decrementAndGet()
            return OpenResult.GlobalLimit
        }
        var opened: Stream? = null
        streams.compute(memberId) { _, current ->
            val set = current ?: ConcurrentHashMap.newKeySet<Stream>()
            if (set.size < maxStreamsPerMember) {
                val stream = Stream(memberId = memberId, sessionTokenHash = sessionTokenHash)
                set += stream
                opened = stream
            }
            set.takeIf { it.isNotEmpty() }
        }
        val stream = opened
        if (stream == null) {
            total.decrementAndGet()
            return OpenResult.PerMemberLimit
        }
        return OpenResult.Opened(stream)
    }

    /** The engine may never run the writer of a response whose client vanished first; its slot must not stay taken for good. */
    private fun evictNeverStarted(memberId: Uuid) {
        val now = System.nanoTime()
        streams[memberId]?.filter { !it.started && now - it.openedAtNanos > NEVER_STARTED_AFTER_NANOS }?.forEach(::release)
    }

    /** Idempotent: a second call for the same stream changes nothing. */
    fun release(stream: Stream) {
        var removed = false
        streams.compute(stream.memberId) { _, current ->
            if (current != null && current.remove(stream)) removed = true
            current?.takeIf { it.isNotEmpty() }
        }
        if (removed) total.decrementAndGet()
        stream.closed.complete(Unit)
        stream.signals.close()
    }

    fun notifyMembers(memberIds: Collection<Uuid>) {
        for (id in memberIds) {
            val set = streams[id] ?: continue
            set.forEach { it.signals.trySend(Unit) }
        }
    }

    fun closeSession(sessionTokenHash: String) = closeWhere { it.sessionTokenHash == sessionTokenHash }

    fun closeMember(
        memberId: Uuid,
        exceptSessionTokenHash: String? = null,
    ) = closeWhere { it.memberId == memberId && it.sessionTokenHash != exceptSessionTokenHash }

    fun closeAll() = closeWhere { true }

    /** V1.9.392 -- a snapshot of the session token hashes of the open streams, for [MessagingStreamRevalidator]. Never logged. */
    fun openSessionHashes(): Set<String> =
        streams.values
            .flatMap { set -> set.map { it.sessionTokenHash } }
            .toSet()

    internal fun openCount(memberId: Uuid): Int = streams[memberId]?.size ?: 0

    internal fun totalOpen(): Int = total.get()

    private fun closeWhere(predicate: (Stream) -> Boolean) {
        val victims = streams.values.flatMap { set -> set.filter(predicate) }
        // Completing `closed` ends the loop of the stream, whose `finally` releases it.
        victims.forEach { it.closed.complete(Unit) }
    }
}
