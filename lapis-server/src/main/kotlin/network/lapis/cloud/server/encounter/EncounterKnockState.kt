package network.lapis.cloud.server.encounter

import network.lapis.cloud.shared.domain.EncounterKnockStatus
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Welle V1.9.366 (encounter room stage 3, wave 7) -- the ONLY state of the optional "knocking at occupied tables": open requests, the
 * single-use grants that follow an acceptance and the cooldowns. **Held in memory only, never persisted, never logged, never audited**
 * (no logger, no `suspend`, no transaction in this file -- a tripwire test pins that): a record of who asked to sit down with whom would be a
 * lasting trace of social contacts (Art. 9 GDPR). Lost on a restart (everybody just knocks again), dropped with the session
 * ([clear], [retainOnly]), per server instance. Same shape as [EncounterTableState].
 *
 * **Lock order (no exception):** `EncounterTableState.lock` BEFORE `EncounterKnockState.lock`, never the other way round. This class never
 * calls [EncounterTableState]; [consumeGrant] is called by the admit gate of `EncounterTableState.join` while it holds the table lock.
 *
 * Deliberately bound to nothing LiveKit: a room rotation leaves a grant valid, the grant only admits ONE `join` of the requester at the
 * requested table within [GRANT_TTL]. Bounded everywhere ([MAX_SESSIONS], [MAX_TRACKED] entries per session).
 */
open class EncounterKnockState(
    private val clock: () -> Instant = { Clock.System.now() },
) {
    private val lock = Any()
    private val sessions = HashMap<Uuid, SessionKnocks>()

    private class Request(
        val requestId: Uuid,
        val requesterId: Uuid,
        val table: Int,
        val expiresAt: Instant,
    )

    private class Grant(
        val requesterId: Uuid,
        val table: Int,
        val expiresAt: Instant,
    )

    private class SessionKnocks {
        val open = HashMap<Uuid, Request>()
        val grants = HashMap<Uuid, Grant>()

        /** (requester, table) -> start of the last request; only for the cooldown. */
        val lastStart = HashMap<Pair<Uuid, Int>, Instant>()

        /** requester -> (table, when the request closed without a grant). Shown as CLOSED for [RETRY_COOLDOWN]; refusal and timeout alike. */
        val closedFor = HashMap<Uuid, Pair<Int, Instant>>()

        /** requestId -> expiry of the request: answered requests answer [AnswerOutcome.AlreadyAnswered] for the rest of their lifetime. */
        val answered = HashMap<Uuid, Instant>()

        fun size(): Int = open.size + grants.size + lastStart.size + closedFor.size + answered.size
    }

    sealed interface KnockOutcome {
        data class Pending(
            val requestId: Uuid,
        ) : KnockOutcome

        data class Cooldown(
            val retryAfter: Duration,
        ) : KnockOutcome

        /** The person already has an open request (or a grant). */
        data object Busy : KnockOutcome

        /** The table already has [MAX_OPEN_PER_TABLE] open requests. */
        data object TableBusy : KnockOutcome

        /** The bounded state is full (the caller maps this to "service busy"). */
        data object Full : KnockOutcome
    }

    sealed interface AnswerOutcome {
        data object Granted : AnswerOutcome

        data object Declined : AnswerOutcome

        data object AlreadyAnswered : AnswerOutcome

        /** Unknown, expired or addressed to another table -- always the same (no oracle). */
        data object Gone : AnswerOutcome
    }

    data class OwnView(
        val status: EncounterKnockStatus,
        val table: Int?,
        val left: Duration,
        val retryAfter: Duration,
    )

    data class Incoming(
        val requestId: Uuid,
        val requesterId: Uuid,
        val left: Duration,
    )

    /** Starts a request of [requesterId] for [table]. The caller has already checked that knocking is needed and allowed. */
    fun knock(
        sessionRoomId: Uuid,
        requesterId: Uuid,
        table: Int,
    ): KnockOutcome =
        synchronized(lock) {
            val now = clock()
            expireLocked(now)
            val existing = sessions[sessionRoomId]
            if (existing == null && sessions.size >= MAX_SESSIONS) return@synchronized KnockOutcome.Full
            val sess = existing ?: SessionKnocks()
            val last = sess.lastStart[requesterId to table]
            if (last != null && now < last + RETRY_COOLDOWN) return@synchronized KnockOutcome.Cooldown(last + RETRY_COOLDOWN - now)
            if (sess.open.values.any { it.requesterId == requesterId } || sess.grants.containsKey(requesterId)) {
                return@synchronized KnockOutcome.Busy
            }
            if (sess.open.values.count { it.table == table } >= MAX_OPEN_PER_TABLE) return@synchronized KnockOutcome.TableBusy
            if (sess.size() >= MAX_TRACKED) return@synchronized KnockOutcome.Full
            val request = Request(requestId = Uuid.random(), requesterId = requesterId, table = table, expiresAt = now + REQUEST_TTL)
            sess.open[request.requestId] = request
            sess.lastStart[requesterId to table] = now
            sess.closedFor.remove(requesterId)
            sessions[sessionRoomId] = sess
            KnockOutcome.Pending(request.requestId)
        }

    /**
     * A person who sits at [responderTable] answers [requestId]. The table check happens HERE, under the lock: a request for another table
     * is [AnswerOutcome.Gone]. The FIRST answer wins; every later one is [AnswerOutcome.AlreadyAnswered].
     */
    fun answer(
        sessionRoomId: Uuid,
        requestId: Uuid,
        responderTable: Int,
        accept: Boolean,
    ): AnswerOutcome =
        synchronized(lock) {
            val now = clock()
            expireLocked(now)
            val sess = sessions[sessionRoomId] ?: return@synchronized AnswerOutcome.Gone
            val request = sess.open[requestId]
            if (request == null) {
                return@synchronized if (requestId in sess.answered) AnswerOutcome.AlreadyAnswered else AnswerOutcome.Gone
            }
            if (request.table != responderTable) return@synchronized AnswerOutcome.Gone
            sess.open.remove(requestId)
            sess.answered[requestId] = request.expiresAt
            if (accept) {
                sess.grants[request.requesterId] =
                    Grant(requesterId = request.requesterId, table = request.table, expiresAt = now + GRANT_TTL)
                AnswerOutcome.Granted
            } else {
                sess.closedFor[request.requesterId] = request.table to now
                AnswerOutcome.Declined
            }
        }

    /** Closes the requester's own request AND drops a grant (idempotent). The cooldown of the last start stays. */
    fun withdraw(
        sessionRoomId: Uuid,
        requesterId: Uuid,
    ) {
        synchronized(lock) {
            val sess = sessions[sessionRoomId] ?: return@synchronized
            dropRequesterLocked(sess = sess, requesterId = requesterId)
            sess.closedFor.remove(requesterId)
            dropIfEmpty(sessionRoomId = sessionRoomId, sess = sess)
        }
    }

    /**
     * Single use, atomic: removes the grant of [requesterId] in ANY case (fail closed) and returns `true` only if it was still valid and
     * for [table]. Called by the admit gate of `EncounterTableState.join` under the table lock.
     */
    fun consumeGrant(
        sessionRoomId: Uuid,
        requesterId: Uuid,
        table: Int,
    ): Boolean =
        synchronized(lock) {
            val now = clock()
            val sess = sessions[sessionRoomId] ?: return@synchronized false
            val grant = sess.grants.remove(requesterId)
            dropIfEmpty(sessionRoomId = sessionRoomId, sess = sess)
            grant != null && grant.table == table && now < grant.expiresAt
        }

    fun own(
        sessionRoomId: Uuid,
        requesterId: Uuid,
    ): OwnView =
        synchronized(lock) {
            val now = clock()
            expireLocked(now)
            val sess = sessions[sessionRoomId] ?: return@synchronized NO_VIEW
            sess.open.values.firstOrNull { it.requesterId == requesterId }?.let {
                return@synchronized OwnView(
                    status = EncounterKnockStatus.PENDING,
                    table = it.table,
                    left = it.expiresAt - now,
                    retryAfter = Duration.ZERO,
                )
            }
            sess.grants[requesterId]?.let {
                return@synchronized OwnView(
                    status = EncounterKnockStatus.GRANTED,
                    table = it.table,
                    left = it.expiresAt - now,
                    retryAfter = Duration.ZERO,
                )
            }
            sess.closedFor[requesterId]?.let { (table, _) ->
                // The cooldown counts from the START of the request; a request that ran out unanswered has none left.
                val last = sess.lastStart[requesterId to table]
                val retry = if (last == null) Duration.ZERO else (last + RETRY_COOLDOWN - now).coerceAtLeast(Duration.ZERO)
                return@synchronized OwnView(status = EncounterKnockStatus.CLOSED, table = table, left = Duration.ZERO, retryAfter = retry)
            }
            NO_VIEW
        }

    /** The open requests for [table], oldest expiry first, at most [MAX_OPEN_PER_TABLE]. */
    fun incoming(
        sessionRoomId: Uuid,
        table: Int,
    ): List<Incoming> =
        synchronized(lock) {
            val now = clock()
            expireLocked(now)
            val sess = sessions[sessionRoomId] ?: return@synchronized emptyList()
            sess.open.values
                .filter { it.table == table }
                .sortedBy { it.expiresAt }
                .take(MAX_OPEN_PER_TABLE)
                .map { Incoming(requestId = it.requestId, requesterId = it.requesterId, left = it.expiresAt - now) }
        }

    /** The table became empty: every request and grant for it closes (no cooldown is shown for it). */
    fun closeTable(
        sessionRoomId: Uuid,
        table: Int,
    ) {
        synchronized(lock) {
            val sess = sessions[sessionRoomId] ?: return@synchronized
            sess.open.values.removeAll { it.table == table }
            sess.grants.values.removeAll { it.table == table }
            sess.closedFor.values.removeAll { it.first == table }
            dropIfEmpty(sessionRoomId = sessionRoomId, sess = sess)
        }
    }

    /**
     * The person left the room, sat down elsewhere or lost the congregation role: every request and grant of theirs ends. The retry cooldown
     * ([SessionKnocks.lastStart]) stays on purpose (it expires by itself): otherwise a seat change or a re-entry would reset it and the table
     * could be flooded with requests.
     */
    fun forgetMember(
        sessionRoomId: Uuid,
        memberId: Uuid,
    ) {
        synchronized(lock) {
            val sess = sessions[sessionRoomId] ?: return@synchronized
            dropRequesterLocked(sess = sess, requesterId = memberId)
            sess.closedFor.remove(memberId)
            dropIfEmpty(sessionRoomId = sessionRoomId, sess = sess)
        }
    }

    /** Drops everything of [sessionRoomId] (the option is switched off or the room is closed). */
    fun clear(sessionRoomId: Uuid) {
        synchronized(lock) { sessions.remove(sessionRoomId) }
    }

    /** Drops the state of every session NOT in [open]. */
    fun retainOnly(open: Set<Uuid>) {
        synchronized(lock) { sessions.keys.removeAll { it !in open } }
    }

    /** Housekeeping: drops everything that is over. */
    fun expire() {
        synchronized(lock) { expireLocked(clock()) }
    }

    /** Number of sessions with any state (test/diagnostic aid). */
    fun trackedSessions(): Int = synchronized(lock) { sessions.size }

    private fun dropRequesterLocked(
        sess: SessionKnocks,
        requesterId: Uuid,
    ) {
        sess.open.values.removeAll { it.requesterId == requesterId }
        sess.grants.remove(requesterId)
    }

    private fun expireLocked(now: Instant) {
        val gone = ArrayList<Uuid>()
        sessions.forEach { (id, sess) ->
            // A request or a grant that ran out unanswered looks exactly like a refusal to the requester (CLOSED).
            sess.open.values
                .filter { it.expiresAt <= now }
                .forEach { sess.closedFor[it.requesterId] = it.table to it.expiresAt }
            sess.grants.values
                .filter { it.expiresAt <= now }
                .forEach { sess.closedFor[it.requesterId] = it.table to it.expiresAt }
            sess.open.values.removeAll { it.expiresAt <= now }
            sess.grants.values.removeAll { it.expiresAt <= now }
            sess.answered.values.removeAll { it <= now }
            sess.lastStart.values.removeAll { it + RETRY_COOLDOWN <= now }
            sess.closedFor.values.removeAll { it.second + RETRY_COOLDOWN <= now }
            if (sess.size() == 0) gone += id
        }
        gone.forEach { sessions.remove(it) }
    }

    private fun dropIfEmpty(
        sessionRoomId: Uuid,
        sess: SessionKnocks,
    ) {
        if (sess.size() == 0) sessions.remove(sessionRoomId)
    }

    companion object {
        val REQUEST_TTL = 60.seconds
        val GRANT_TTL = 30.seconds
        val RETRY_COOLDOWN = 30.seconds
        const val MAX_OPEN_PER_TABLE = 3
        const val MAX_OPEN_PER_PERSON = 1
        const val MAX_TRACKED = 512
        const val MAX_SESSIONS = 64
        private val NO_VIEW = OwnView(status = EncounterKnockStatus.NONE, table = null, left = Duration.ZERO, retryAfter = Duration.ZERO)
    }
}
