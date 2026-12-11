package network.lapis.cloud.server.encounter

import network.lapis.cloud.server.conference.MAX_UPDATE_SUBSCRIPTION_TRACKS
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_DISPLACE_MARGIN
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_GLOBAL_CALLS_PER_SECOND
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_HEAR_TILES
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_KEEP_TILES
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_LINGER_MS
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_LISTENER_MIN_INTERVAL_MS
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_MAX_LISTENERS
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_MAX_SESSION_SUBSCRIPTIONS
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_MAX_SOURCES
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_SESSION_CALLS_PER_SECOND
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_TARGET_SOURCES
import network.lapis.cloud.shared.domain.encounterProximityDistance
import kotlin.uuid.Uuid

/**
 * Welle V1.9.362 -- the pure decision logic of "Hoeren in der Naehe": who is subscribed to whose microphone track. No I/O, no clock of its own
 * (the monotonic clock is injected), nothing written anywhere: the believed state lives only in this object's memory and is dropped with
 * [forget]. The coordinator turns the returned [Call]s into LiveKit requests and reports success with [confirm].
 *
 * Rules (constants in the shared module): subscribe within 4.0 tiles, keep up to 5.0 (hysteresis, a lingering subscription is dropped only after
 * 1.5 s outside), about 6 sources per listener and never more than 8 (believed plus pending), a newcomer displaces the worst kept source only
 * with a one-tile advantage. Pacing: one call per listener per 400 ms, no flip of one pair faster than 400 ms, 40 calls per second overall,
 * shared fairly (round robin). A call that is not confirmed changes nothing and is planned again.
 */
class EncounterProximityPlanner(
    private val monoMs: () -> Long,
) {
    data class Source(
        val identity: String,
        val trackSid: String,
        val x: Int,
        val y: Int,
    )

    data class Listener(
        val identity: String,
        val participantSid: String,
        val x: Int,
        val y: Int,
    )

    /** One `UpdateSubscriptions` request. */
    data class Call(
        val session: Uuid,
        val listener: String,
        val trackSids: List<String>,
        val subscribe: Boolean,
        /** V1.9.363: the generation of [session] when the call was planned; a [forget] in between makes [confirm] ignore it. */
        val generation: Long = 0L,
    )

    private class Sub(
        val sourceIdentity: String,
        var outsideSince: Long?,
    )

    private class ListenerState(
        var participantSid: String,
    ) {
        val believed = HashMap<String, Sub>()
        val pendingIdentity = HashMap<String, String>()
        val lastChange = HashMap<String, Long>()
        var lastCallMs: Long = Long.MIN_VALUE / 2
    }

    private val lock = Any()
    private val states = HashMap<Pair<Uuid, String>, ListenerState>()
    private var bucket: Double = ENCOUNTER_PROXIMITY_GLOBAL_CALLS_PER_SECOND.toDouble()
    private var bucketMs: Long? = null
    private var rotation = 0

    // V1.9.363: one generation per session (raised by forget) and one token bucket per session on top of the global one.
    private val generations = HashMap<Uuid, Long>()

    private class SessionBucket(
        var tokens: Double,
        var ms: Long,
    )

    private val sessionBuckets = HashMap<Uuid, SessionBucket>()

    /**
     * The calls to make now for [session]. [liveTracks] = every published microphone track still in the room (a believed subscription whose track
     * is gone is dropped silently, one whose track is still there but is no source any more is cancelled with a call). Listeners beyond the
     * first [ENCOUNTER_PROXIMITY_MAX_LISTENERS] (by identity) are ignored.
     */
    fun plan(
        session: Uuid,
        listeners: List<Listener>,
        sources: List<Source>,
        liveTracks: Set<String> = sources.mapTo(HashSet()) { it.trackSid },
        // V1.9.363: listeners that wait in a backoff keep their believed state but get no call and use no budget.
        hold: Set<String> = emptySet(),
        // V1.9.363: the generation the caller saw when it took its listing; a session that was forgotten since gets no calls from stale data.
        expectedGeneration: Long? = null,
    ): List<Call> =
        synchronized(lock) {
            if (expectedGeneration != null && expectedGeneration != (generations[session] ?: 0L)) return@synchronized emptyList()
            val now = monoMs()
            refillLocked(now)
            val ordered = listeners.sortedBy { it.identity }.take(ENCOUNTER_PROXIMITY_MAX_LISTENERS)
            val keep = ordered.mapTo(HashSet()) { it.identity }
            states.keys.removeAll { it.first == session && it.second !in keep }
            if (ordered.isEmpty()) return@synchronized emptyList()
            val generation = generations[session] ?: 0L
            val sessionBucket = refillSessionLocked(session = session, now = now)
            val start = rotation++ % ordered.size
            val out = ArrayList<Call>()
            for (i in ordered.indices) {
                val listener = ordered[(start + i) % ordered.size]
                val state = states.getOrPut(session to listener.identity) { ListenerState(listener.participantSid) }
                if (state.participantSid != listener.participantSid) {
                    state.believed.clear()
                    state.pendingIdentity.clear()
                    state.lastChange.clear()
                    state.participantSid = listener.participantSid
                }
                if (listener.identity in hold) continue
                val call =
                    planListener(
                        session = session,
                        listener = listener,
                        state = state,
                        sources = sources,
                        liveTracks = liveTracks,
                        now = now,
                    )
                if (call != null &&
                    bucket >= 1.0 &&
                    sessionBucket.tokens >= 1.0 &&
                    fitsSessionBoundLocked(session = session, call = call)
                ) {
                    bucket -= 1.0
                    sessionBucket.tokens -= 1.0
                    state.lastCallMs = now
                    for (sid in call.trackSids) state.lastChange[sid] = now
                    out += call.copy(generation = generation)
                }
            }
            out
        }

    /** Takes over the believed state after [call] succeeded. */
    fun confirm(call: Call) {
        synchronized(lock) {
            if (call.generation != (generations[call.session] ?: 0L)) return
            val state = states[call.session to call.listener] ?: return
            if (call.subscribe) {
                for (sid in call.trackSids) {
                    val identity = state.pendingIdentity.remove(sid) ?: continue
                    state.believed[sid] = Sub(sourceIdentity = identity, outsideSince = null)
                }
            } else {
                for (sid in call.trackSids) state.believed.remove(sid)
            }
        }
    }

    /** Drops everything known about [session]. */
    fun forget(session: Uuid) {
        synchronized(lock) {
            states.keys.removeAll { it.first == session }
            sessionBuckets.remove(session)
            // A reply that arrives after this (a call planned before) belongs to the old generation and is ignored by confirm().
            generations[session] = (generations[session] ?: 0L) + 1L
        }
    }

    /** Drops everything known about one [listener] (it was removed from the room; its subscriptions are gone with it). */
    fun forgetListener(
        session: Uuid,
        listener: String,
    ) {
        synchronized(lock) { states.remove(session to listener) }
    }

    /** All believed subscriptions of [session] (test aid). */
    fun totalBelieved(session: Uuid): Int {
        synchronized(lock) {
            val own = states.filterKeys { it.first == session }
            return own.values.sumOf { it.believed.size }
        }
    }

    /** The current generation of [session] (test aid). */
    fun generationOf(session: Uuid): Long = synchronized(lock) { generations[session] ?: 0L }

    /** How many subscriptions [listener] is believed to hold (test aid). */
    fun believedCount(
        session: Uuid,
        listener: String,
    ): Int = synchronized(lock) { states[session to listener]?.believed?.size ?: 0 }

    /** The track ids [listener] is believed to be subscribed to (test aid). */
    fun believedTracks(
        session: Uuid,
        listener: String,
    ): Set<String> = synchronized(lock) { states[session to listener]?.believed?.keys?.toSet() ?: emptySet() }

    private fun refillSessionLocked(
        session: Uuid,
        now: Long,
    ): SessionBucket {
        val b =
            sessionBuckets.getOrPut(
                session,
            ) { SessionBucket(tokens = ENCOUNTER_PROXIMITY_SESSION_CALLS_PER_SECOND.toDouble(), ms = now) }
        if (now > b.ms) {
            b.tokens =
                minOf(
                    ENCOUNTER_PROXIMITY_SESSION_CALLS_PER_SECOND.toDouble(),
                    b.tokens + (now - b.ms) * ENCOUNTER_PROXIMITY_SESSION_CALLS_PER_SECOND / MS_PER_SECOND,
                )
        }
        b.ms = now
        return b
    }

    /** Defence in depth: believed subscriptions of the session plus a new subscribe call never exceed the hard bound of the session. */
    private fun fitsSessionBoundLocked(
        session: Uuid,
        call: Call,
    ): Boolean {
        if (!call.subscribe) return true
        val believed = states.filterKeys { it.first == session }.values.sumOf { it.believed.size }
        return believed + call.trackSids.size <= ENCOUNTER_PROXIMITY_MAX_SESSION_SUBSCRIPTIONS
    }

    private fun refillLocked(now: Long) {
        val last = bucketMs
        if (last != null && now > last) {
            bucket =
                minOf(
                    ENCOUNTER_PROXIMITY_GLOBAL_CALLS_PER_SECOND.toDouble(),
                    bucket + (now - last) * ENCOUNTER_PROXIMITY_GLOBAL_CALLS_PER_SECOND / MS_PER_SECOND,
                )
        }
        bucketMs = now
    }

    private class Ranked(
        val trackSid: String,
        val identity: String,
        val d: Double,
    )

    private fun planListener(
        session: Uuid,
        listener: Listener,
        state: ListenerState,
        sources: List<Source>,
        liveTracks: Set<String>,
        now: Long,
    ): Call? {
        val others = sources.filter { it.identity != listener.identity }
        val byTrack = others.associateBy { it.trackSid }
        val distance = { s: Source -> encounterProximityDistance(ax = listener.x, ay = listener.y, bx = s.x, by = s.y) }
        val toUnsub = LinkedHashSet<String>()
        val kept = ArrayList<Ranked>()
        val gone = ArrayList<String>()
        for ((sid, sub) in state.believed) {
            val source = byTrack[sid]
            if (source == null) {
                if (sid in liveTracks) toUnsub += sid else gone += sid
                continue
            }
            val d = distance(source)
            if (d <= ENCOUNTER_PROXIMITY_KEEP_TILES) {
                sub.outsideSince = null
                kept += Ranked(trackSid = sid, identity = source.identity, d = d)
            } else {
                val since = sub.outsideSince ?: now.also { sub.outsideSince = it }
                if (now - since >=
                    ENCOUNTER_PROXIMITY_LINGER_MS
                ) {
                    toUnsub += sid
                } else {
                    kept += Ranked(trackSid = sid, identity = source.identity, d = d)
                }
            }
        }
        gone.forEach { state.believed.remove(it) }
        val candidates =
            others
                .asSequence()
                .filter { it.trackSid !in state.believed }
                .map { Ranked(trackSid = it.trackSid, identity = it.identity, d = distance(it)) }
                .filter { it.d <= ENCOUNTER_PROXIMITY_HEAR_TILES }
                .filter { now - (state.lastChange[it.trackSid] ?: Long.MIN_VALUE / 2) >= ENCOUNTER_PROXIMITY_LISTENER_MIN_INTERVAL_MS }
                .sortedWith(compareBy({ it.d }, { it.identity }, { it.trackSid }))
                .toList()
        // A displacement is carried out in two ticks (subscribe first, bound-limited): once the newcomer is believed, the surplus worst source
        // must go, otherwise the listener drifts up to the maximum.
        while (kept.size > ENCOUNTER_PROXIMITY_TARGET_SOURCES) {
            val surplus = kept.maxWithOrNull(compareBy({ it.d }, { it.identity }, { it.trackSid })) ?: break
            kept.remove(surplus)
            toUnsub += surplus.trackSid
        }
        val toSub = ArrayList<Ranked>()
        for (c in candidates) {
            if (kept.size + toSub.size < ENCOUNTER_PROXIMITY_TARGET_SOURCES) {
                toSub += c
            } else {
                val worst = kept.maxWithOrNull(compareBy({ it.d }, { it.identity }, { it.trackSid }))
                if (worst != null && c.d <= worst.d - ENCOUNTER_PROXIMITY_DISPLACE_MARGIN) {
                    kept.remove(worst)
                    toUnsub += worst.trackSid
                    toSub += c
                }
            }
        }
        // Hard bound: believed (also lingering and just-cancelled ones, they still count until confirmed) plus pending never exceeds the maximum.
        val room = (ENCOUNTER_PROXIMITY_MAX_SOURCES - state.believed.size).coerceAtLeast(0)
        val subs = toSub.take(room)
        if (now - state.lastCallMs < ENCOUNTER_PROXIMITY_LISTENER_MIN_INTERVAL_MS) return null
        val unsubReady =
            toUnsub.filter {
                now - (state.lastChange[it] ?: Long.MIN_VALUE / 2) >= ENCOUNTER_PROXIMITY_LISTENER_MIN_INTERVAL_MS
            }
        // One call carries one direction. Subscribing first is allowed only because the bound above already counts it (a listener at the
        // maximum gets no subscription slot); a displaced source is therefore cancelled in a LATER tick, by the surplus loop above, once the
        // newcomer is believed.
        return when {
            subs.isNotEmpty() -> {
                state.pendingIdentity.clear()
                subs.forEach { state.pendingIdentity[it.trackSid] = it.identity }
                Call(
                    session = session,
                    listener = listener.identity,
                    trackSids = subs.take(MAX_UPDATE_SUBSCRIPTION_TRACKS).map { it.trackSid },
                    subscribe = true,
                )
            }
            unsubReady.isNotEmpty() ->
                Call(
                    session = session,
                    listener = listener.identity,
                    trackSids = unsubReady.take(MAX_UPDATE_SUBSCRIPTION_TRACKS),
                    subscribe = false,
                )
            else -> null
        }
    }

    private companion object {
        const val MS_PER_SECOND = 1000.0
    }
}
