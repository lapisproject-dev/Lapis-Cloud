package network.lapis.cloud.server.encounter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import network.lapis.cloud.server.conference.LiveKitAdminClient
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.server.conference.LiveKitParticipantInfo
import network.lapis.cloud.server.conference.rateLimited
import network.lapis.cloud.server.ops.MaintenanceGate
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_TICK_MS
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

// Privacy rule of this file (Art. 9 GDPR): the logs name COUNTS and exception class names only -- never an identity, member, room, track or coordinate.
private val logger = KotlinLogging.logger {}

/**
 * Welle V1.9.362 -- carries out "Hoeren in der Naehe": every [tickMs] it reads who stands where ([EncounterMapState.proximityView], a copy kept
 * in a local scope), asks the [EncounterProximityPlanner] what to (un)subscribe and sends exactly that to LiveKit (`UpdateSubscriptions`).
 *
 * - **Enforcement**: the proximity room token has `canSubscribe = false`, so what somebody hears is decided only here. A person connected to the
 *   proximity room who is not an eligible walker (at a table, removed, silenced, a guest with a leaked token) is removed from that room.
 *   Sitting down at a table therefore ends the proximity microphone; later the client joins again with a closed microphone.
 * - **Cleanup**: a session that is gone loses its room ([retainOnly], called by the poller), orphaned rooms (restart) are swept at the start and
 *   then every minute.
 * - **Failure isolation**: nothing here is in a transaction; every error is caught (the main room and the tables never depend on it).
 *
 * Nothing is stored. No log line names a person, a position or a room.
 *
 * V1.9.363 hardening: a failing call backs off ([EncounterProximityBackoff], 429-aware); five failures in a row of one listener remove it from the
 * room (fail closed -- a subscription that cannot be cancelled must not live on); a session that stays unreachable for [sessionGiveUpMs] is
 * switched OFF (never on) and announced; everything that is not eligible any more is removed in the same tick, or at the next tick when the time budget is spent (not at the next listing);
 * the LiveKit calls of the tick and the cleanup have a timeout and a session has a time budget per tick (listing, removal, subscriptions); aggregated numbers ([EncounterProximityStats]) are logged once a minute.
 */
class EncounterProximityCoordinator(
    private val liveKit: LiveKitAdminClient,
    private val mapState: EncounterMapState,
    private val tableState: EncounterTableState,
    private val moderationState: EncounterModerationState,
    private val proximityState: EncounterProximityState,
    private val planner: EncounterProximityPlanner,
    private val liveKitEnabled: Boolean,
    private val instanceEnabled: Boolean,
    private val tickMs: Long = ENCOUNTER_PROXIMITY_TICK_MS,
    private val listEveryTicks: Int = 5,
    private val sweepEveryTicks: Int = 300,
    private val monoMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    private val backoff: EncounterProximityBackoff = EncounterProximityBackoff(monoMs = monoMs),
    private val stats: EncounterProximityStats = EncounterProximityStats(),
    private val announcer: EncounterProximityAnnouncer = EncounterProximityAnnouncer(liveKit = liveKit, mapState = mapState),
    private val tickBudgetMs: Long = 1_000L,
    private val callTimeoutMs: Long = 2_000L,
    private val maxListenerFailures: Int = 5,
    private val sessionGiveUpMs: Long = 60_000L,
    private val statsEveryTicks: Int = 300,
    private val forcedListMinIntervalMs: Long = 400L,
) {
    private val scope = pollerScope("EncounterProximityCoordinator")
    private val liveness = PollerLiveness(name = "EncounterProximityCoordinator", expectedInterval = { tickMs.milliseconds })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "EncounterProximityCoordinator", scope = scope, liveness = liveness) { stop() }
    private var job: Job? = null
    private var ticks = 0L

    // Written by the tick coroutine, removed by RPC coroutines: concurrent map. Each entry remembers the room it was listed for, so a tick that
    // finishes after an activation replaced the room can never feed stale track ids into the new room (see tickSession).
    private class Roster(
        val room: String,
        val participants: List<LiveKitParticipantInfo>,
        val listedAtMs: Long,
    )

    private val roster = ConcurrentHashMap<Uuid, Roster>()

    // The outcome of one guarded LiveKit call: the value, or the failure (`error == null` = a timeout or an unexpected exception).
    private sealed interface Outcome<out T> {
        class Ok<T>(
            val value: T,
        ) : Outcome<T>

        class Failed(
            val error: LiveKitAdminException?,
        ) : Outcome<Nothing>
    }

    private suspend fun <T : Any> attempt(block: suspend () -> T): Outcome<T> =
        try {
            val value = withTimeoutOrNull(callTimeoutMs) { block() }
            if (value == null) Outcome.Failed(null) else Outcome.Ok(value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LiveKitAdminException) {
            Outcome.Failed(e)
        } catch (e: Exception) {
            Outcome.Failed(null)
        }

    fun start() {
        if (!liveKitEnabled || !instanceEnabled || job?.isActive == true) return
        job =
            scope.launch {
                MaintenanceGate.shared.awaitBackground { sweepOrphans() }
                launchPollerLoop(liveness = liveness, interval = { tickMs.milliseconds }) { tick() }.join()
            }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** One run over every switched-on session. Never throws. */
    suspend fun tick() {
        if (!liveKitEnabled || !instanceEnabled) return
        val started = monoMs()
        try {
            ticks++
            val sessions = proximityState.all()
            roster.keys.retainAll(sessions.mapTo(HashSet()) { it.sessionRoomId })
            var failed = 0
            val load = TickLoad()
            for (active in sessions) {
                try {
                    tickSession(active = active, load = load)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                }
            }
            if (failed > 0) logger.warn { "encounter proximity: $failed session runs failed" }
            stats.gauges(activeSessions = sessions.size, listeners = load.listeners, believedSubscriptions = load.believed)
            stats.tickDuration(monoMs() - started)
            if (ticks % statsEveryTicks == 0L) {
                val snapshot = stats.snapshotAndReset()
                if (snapshot.activity > 0) logger.info { statsLine(snapshot) }
            }
            if (ticks % sweepEveryTicks == 0L) sweepOrphans()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "encounter proximity: a run failed (${e::class.simpleName})" }
        }
    }

    private class TickLoad {
        var listeners = 0
        var believed = 0
    }

    private fun stillRuns(
        session: Uuid,
        room: String,
    ): Boolean = proximityState.activeOf(session)?.livekitRoom == room

    private suspend fun tickSession(
        active: EncounterProximityState.Active,
        load: TickLoad,
    ) {
        val session = active.sessionRoomId
        val room = active.livekitRoom
        val sessionKey = EncounterProximityBackoff.Key(session = session, listener = null)
        // The generation this tick works on: an activation in between raises it and the planner then refuses stale calls.
        val generation = planner.generationOf(session)
        // A session that stayed unreachable for too long is switched OFF (fail closed; never on).
        val failingSince = backoff.failingSinceMs(sessionKey)
        if (failingSince != null && monoMs() - failingSince >= sessionGiveUpMs) {
            giveUp(active)
            return
        }
        // Waiting in a backoff is not counted: `backoffs` counts the events that START a backoff, not the ticks spent waiting.
        if (!backoff.ready(sessionKey)) return
        var sessionFailed = false
        // ONE time budget per session and tick, shared by the removals of the ineligible and the subscription calls.
        val deadline = monoMs() + tickBudgetMs
        val now = Clock.System.now()
        val eligible =
            mapState
                .proximityView(session)
                .filter { (member, _, _) ->
                    tableState.assignmentOf(sessionRoomId = session, memberId = member, now = now) == null &&
                        !moderationState.isBlocked(sessionRoomId = session, memberId = member) &&
                        !moderationState.isSilenced(sessionRoomId = session, memberId = member)
                }.associate { (member, x, y) -> member.toString() to (x to y) }
        val cached = roster[session]?.takeIf { it.room == room }
        val needsList =
            cached == null ||
                ticks % listEveryTicks == 0L ||
                (
                    // somebody eligible has no entry yet (a newcomer): list again, at most every forcedListMinIntervalMs
                    monoMs() - cached.listedAtMs >= forcedListMinIntervalMs &&
                        eligible.keys.any { id -> cached.participants.none { it.identity == id } }
                )
        var participants = cached?.participants
        var listedAt = cached?.listedAtMs ?: 0L
        if (needsList) {
            when (val listing = attempt { liveKit.listParticipants(room) }) {
                is Outcome.Failed -> {
                    stats.listingFailure()
                    // A failure for a room that was replaced meanwhile says nothing about the new activation.
                    if (stillRuns(session = session, room = room)) failSession(key = sessionKey, error = listing.error)
                    return
                }
                is Outcome.Ok -> {
                    participants = listing.value
                    listedAt = monoMs()
                }
            }
        }
        var current = participants ?: return
        // Everybody in the room who is not an eligible walker goes -- now, also when the roster is a cached one (sat down at a table, blocked,
        // silenced, left the map): the removal ends the subscriptions of that person structurally.
        val ineligible = current.filter { it.identity !in eligible }
        if (ineligible.isNotEmpty()) {
            val removedIds = HashSet<String>()
            var removalStuck = false
            for (p in ineligible) {
                if (monoMs() >= deadline) {
                    // Out of budget: the rest goes at the next tick; the removal loop marks the session as not successful.
                    stats.budgetExhausted()
                    removalStuck = true
                    break
                }
                val key = EncounterProximityBackoff.Key(session = session, listener = p.identity)
                if (!backoff.ready(key)) {
                    // Still waiting after too many failed removals: the session must not count this tick as a success (that would reset its streak).
                    if (backoff.consecutiveFailures(key) >= maxListenerFailures) removalStuck = true
                    continue
                }
                when (val removal = attempt { liveKit.removeParticipant(room = room, identity = p.identity) }) {
                    is Outcome.Ok -> {
                        removedIds += p.identity
                        stats.ineligibleRemoval()
                        planner.forgetListener(session = session, listener = p.identity)
                        backoff.forgetListener(session = session, listener = p.identity)
                    }
                    is Outcome.Failed -> {
                        if (removal.error?.httpStatus == HTTP_NOT_FOUND) {
                            removedIds += p.identity
                            planner.forgetListener(session = session, listener = p.identity)
                            backoff.forgetListener(session = session, listener = p.identity)
                        } else if (removal.error?.rateLimited == true) {
                            failSession(key = sessionKey, error = removal.error)
                            sessionFailed = true
                            break
                        } else {
                            backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null)
                            if (backoff.consecutiveFailures(key) < maxListenerFailures) {
                                stats.backoff()
                            } else {
                                // failSession below counts this escalation once (as the session backoff).
                                // Fail closed: somebody who may no longer listen cannot be removed for good -- escalate like a failed
                                // subscription call does, so the session is switched off after its give-up time.
                                failSession(key = sessionKey, error = removal.error)
                                sessionFailed = true
                                break
                            }
                        }
                    }
                }
            }
            if (removalStuck) sessionFailed = true
            if (removedIds.isNotEmpty()) {
                logger.debug { "encounter proximity: ${removedIds.size} ineligible participants removed" }
                current = current.filter { it.identity !in removedIds }
            }
        }
        // Publish the (cleaned) roster only while the session still runs in the room it was taken for.
        if (needsList || ineligible.isNotEmpty()) {
            if (stillRuns(session = session, room = room)) {
                roster[session] =
                    Roster(room = room, participants = current, listedAtMs = listedAt)
            }
        }
        if (sessionFailed) return
        if (!stillRuns(session = session, room = room)) return
        val connected = current.filter { it.identity in eligible }
        val listeners =
            connected.map { p ->
                val (x, y) = eligible.getValue(p.identity)
                EncounterProximityPlanner.Listener(identity = p.identity, participantSid = p.sid, x = x, y = y)
            }
        val micTracks =
            connected.flatMap { p ->
                p.tracks.filter { it.source == MICROPHONE && it.type == AUDIO }.map { p.identity to it.sid }
            }
        val sources =
            micTracks.map { (identity, sid) ->
                val (x, y) = eligible.getValue(identity)
                EncounterProximityPlanner.Source(identity = identity, trackSid = sid, x = x, y = y)
            }
        val live = current.flatMapTo(HashSet()) { p -> p.tracks.filter { it.source == MICROPHONE }.map { it.sid } }
        val held =
            listeners
                .filter {
                    !backoff.ready(EncounterProximityBackoff.Key(session = session, listener = it.identity))
                }.mapTo(HashSet()) { it.identity }
        val calls =
            planner.plan(
                session = session,
                listeners = listeners,
                sources = sources,
                liveTracks = live,
                hold = held,
                expectedGeneration = generation,
            )
        load.listeners += listeners.size
        load.believed += planner.totalBelieved(session)
        var failed = 0
        for (call in calls) {
            if (monoMs() >= deadline) {
                stats.budgetExhausted()
                break
            }
            val key = EncounterProximityBackoff.Key(session = session, listener = call.listener)
            val result =
                attempt {
                    liveKit.updateSubscriptions(
                        room = room,
                        identity = call.listener,
                        trackSids = call.trackSids,
                        subscribe = call.subscribe,
                    )
                }
            when (result) {
                is Outcome.Ok -> {
                    planner.confirm(call)
                    backoff.onSuccess(key)
                    stats.subscriptionCall(call.subscribe)
                }
                is Outcome.Failed -> {
                    // A reply for a room that was replaced meanwhile says nothing about the new activation.
                    if (!stillRuns(session = session, room = room)) break
                    failed++
                    stats.subscriptionFailure()
                    val error = result.error
                    if (error?.rateLimited == true) {
                        stats.rateLimited()
                        failSession(key = sessionKey, error = error)
                        sessionFailed = true
                        break
                    }
                    if (error?.httpStatus == HTTP_NOT_FOUND) {
                        // The listener is gone: nothing to back off, list again and forget what was believed for it.
                        roster.remove(session)
                        planner.forgetListener(session = session, listener = call.listener)
                        continue
                    }
                    backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null)
                    if (backoff.consecutiveFailures(key) < maxListenerFailures) {
                        stats.backoff()
                    } else {
                        // Fail closed: a subscription that cannot be cancelled (or created) for good must not stay -- the listener leaves the room.
                        val removal = attempt { liveKit.removeParticipant(room = room, identity = call.listener) }
                        val removalError = (removal as? Outcome.Failed)?.error
                        if (removal is Outcome.Ok || removalError?.httpStatus == HTTP_NOT_FOUND) {
                            stats.backoff()
                            stats.forcedRemoval()
                            planner.forgetListener(session = session, listener = call.listener)
                            backoff.forgetListener(session = session, listener = call.listener)
                            roster.remove(session)
                        } else {
                            failSession(key = sessionKey, error = removalError)
                            sessionFailed = true
                            break
                        }
                    }
                }
            }
        }
        if (failed > 0) logger.warn { "encounter proximity: $failed subscription calls failed" }
        if (!sessionFailed) backoff.onSuccess(sessionKey)
    }

    private fun failSession(
        key: EncounterProximityBackoff.Key,
        error: LiveKitAdminException?,
    ) {
        backoff.onFailure(key = key, rateLimited = error?.rateLimited == true, retryAfterMs = error?.retryAfterMs)
        stats.backoff()
    }

    /** The session is unreachable for too long: switch it OFF (never on), tell the clients, delete the room. A safety fallback, nothing else. */
    private suspend fun giveUp(active: EncounterProximityState.Active) {
        val session = active.sessionRoomId
        val off = proximityState.deactivateIfEpoch(sessionRoomId = session, epoch = active.epoch) ?: return
        planner.forget(session)
        backoff.forget(session)
        roster.remove(session)
        stats.autoDeactivated()
        logger.warn { "encounter proximity: a session was switched off after lasting LiveKit failures" }
        withTimeoutOrNull(callTimeoutMs) {
            announcer.announce(
                sessionRoomId = session,
                mainRoom = active.mainRoom,
                state = EncounterProximityStateDto(active = false, epoch = active.epoch, generation = off.generation),
            )
        }
        deleteRoomBestEffort(active.livekitRoom)
    }

    /**
     * Switches [sessionRoomId] on: a NEW room (also when it was on before, the old room is deleted -- nothing is carried over) and a new epoch.
     * `null` = too many sessions. A LiveKit failure leaves the session switched off and is rethrown.
     */
    suspend fun activate(
        sessionRoomId: Uuid,
        mainRoom: String,
    ): EncounterProximityStateDto? {
        val activation = proximityState.activate(sessionRoomId = sessionRoomId, mainRoom = mainRoom) ?: return null
        planner.forget(sessionRoomId)
        backoff.forget(sessionRoomId)
        roster.remove(sessionRoomId)
        try {
            liveKit.createRoom(
                name = activation.current.livekitRoom,
                maxParticipants = ROOM_MAX_PARTICIPANTS,
                emptyTimeoutSeconds = ROOM_EMPTY_TIMEOUT_SECONDS,
            )
        } catch (e: Exception) {
            // The previous room (if the session was already on) is gone from the state: delete it so nobody stays connected with frozen subscriptions.
            proximityState.deactivate(sessionRoomId)
            roster.remove(sessionRoomId)
            activation.previousRoom?.let { withContext(NonCancellable) { deleteRoomBestEffort(it) } }
            throw e
        }
        activation.previousRoom?.let { deleteRoomBestEffort(it) }
        return EncounterProximityStateDto(active = true, epoch = activation.current.epoch, generation = activation.current.generation)
    }

    /**
     * Switches the session off and deletes its room (best effort). Idempotent. The state is cleared first, so nothing is planned any more;
     * [fadeGraceMs] > 0 lets the sound run that long before the room goes (the clients fade out softly after the announcement). The deletion runs
     * even when the calling request is cancelled meanwhile.
     */
    suspend fun deactivateAndDelete(
        sessionRoomId: Uuid,
        fadeGraceMs: Long = 0L,
        announce: suspend (generation: Long) -> Unit = {},
    ): Long {
        // Order: the state is cleared FIRST (the function is off on the server whatever happens next), then [announce] runs (any failure of it is
        // swallowed), then the room is deleted after the grace.
        val cleared = proximityState.clear(sessionRoomId)
        val room = cleared.room
        planner.forget(sessionRoomId)
        backoff.forget(sessionRoomId)
        roster.remove(sessionRoomId)
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(callTimeoutMs) { announce(cleared.generation) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn { "encounter proximity: the switch-off could not be announced (${e::class.simpleName})" }
            }
            if (room != null) {
                if (fadeGraceMs > 0) delay(fadeGraceMs.milliseconds)
                deleteRoomBestEffort(room)
            }
        }
        return cleared.generation
    }

    /** Drops every switched-on session that is not in [open] (called by the poller); their rooms are deleted. */
    suspend fun retainOnly(open: Set<Uuid>) {
        val gone = proximityState.all().map { it.sessionRoomId }.filter { it !in open }
        for (id in gone) deactivateAndDelete(sessionRoomId = id)
    }

    /** Deletes proximity rooms nobody switched on (a restart forgets the state, the room outlives it at most until this sweep). */
    suspend fun sweepOrphans() {
        if (!liveKitEnabled) return
        try {
            val known = proximityState.all().mapTo(HashSet()) { it.livekitRoom }
            val rooms = withTimeoutOrNull(callTimeoutMs) { liveKit.listRooms() }
            if (rooms == null) {
                logger.warn { "encounter proximity: the orphan sweep timed out" }
                return
            }
            val orphans = rooms.map { it.name }.filter { proximityState.isProximityRoomName(it) && it !in known }
            for (name in orphans) deleteRoomBestEffort(name)
            if (orphans.isNotEmpty()) logger.info { "encounter proximity: ${orphans.size} orphaned channels deleted" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "encounter proximity: the orphan sweep failed (${e::class.simpleName})" }
        }
    }

    /** Deletes [roomName]; used for a room an activation replaced. */
    suspend fun deleteRoom(roomName: String) = deleteRoomBestEffort(roomName)

    private suspend fun deleteRoomBestEffort(roomName: String) {
        try {
            if (withTimeoutOrNull(callTimeoutMs) { liveKit.deleteRoom(roomName) } == null) {
                logger.warn { "encounter proximity: deleting a channel timed out" }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "encounter proximity: a channel could not be deleted (${e::class.simpleName})" }
        }
    }

    internal companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val HTTP_NOT_FOUND = 404

        /** The once-a-minute line: numbers only (no person, no room, no position). */
        fun statsLine(s: EncounterProximityStats.Snapshot): String =
            listOf(
                "encounter proximity stats (60 s): sessions=${s.activeSessions} listeners=${s.listeners} subscriptions=${s.believedSubscriptions}",
                "subscribeCalls=${s.subscribeCalls} unsubscribeCalls=${s.unsubscribeCalls} failed=${s.failedCalls}",
                "rateLimited=${s.rateLimited} backoffs=${s.backoffs} forcedRemovals=${s.forcedRemovals}",
                "listingFailures=${s.listingFailures} ineligibleRemovals=${s.ineligibleRemovals} budgetExhausted=${s.budgetExhausted}",
                "autoDeactivations=${s.autoDeactivations} maxTickMs=${s.maxTickMs}",
            ).joinToString(" ")

        const val MICROPHONE = "MICROPHONE"
        const val AUDIO = "AUDIO"
        const val ROOM_MAX_PARTICIPANTS = 25
        const val ROOM_EMPTY_TIMEOUT_SECONDS = 60
    }
}
