package network.lapis.cloud.server.encounter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import network.lapis.cloud.server.conference.LiveKitAdminClient
import network.lapis.cloud.server.conference.LiveKitParticipantInfo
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
) {
    private var job: Job? = null
    private var ticks = 0L

    // Written by the tick coroutine, removed by RPC coroutines: concurrent map. Each entry remembers the room it was listed for, so a tick that
    // finishes after an activation replaced the room can never feed stale track ids into the new room (see tickSession).
    private class Roster(
        val room: String,
        val participants: List<LiveKitParticipantInfo>,
    )

    private val roster = ConcurrentHashMap<Uuid, Roster>()

    fun start() {
        if (!liveKitEnabled || !instanceEnabled || job?.isActive == true) return
        job =
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                sweepOrphans()
                while (isActive) {
                    tick()
                    delay(tickMs.milliseconds)
                }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** One run over every switched-on session. Never throws. */
    suspend fun tick() {
        if (!liveKitEnabled || !instanceEnabled) return
        try {
            ticks++
            val sessions = proximityState.all()
            roster.keys.retainAll(sessions.mapTo(HashSet()) { it.sessionRoomId })
            var failed = 0
            for (active in sessions) {
                try {
                    tickSession(active)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                }
            }
            if (failed > 0) logger.warn { "encounter proximity: $failed session runs failed" }
            if (ticks % sweepEveryTicks == 0L) sweepOrphans()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "encounter proximity: a run failed (${e::class.simpleName})" }
        }
    }

    private suspend fun tickSession(active: EncounterProximityState.Active) {
        val session = active.sessionRoomId
        val room = active.livekitRoom
        val now = Clock.System.now()
        val eligible =
            mapState
                .proximityView(session)
                .filter { (member, _, _) ->
                    tableState.assignmentOf(sessionRoomId = session, memberId = member, now = now) == null &&
                        !moderationState.isBlocked(sessionRoomId = session, memberId = member) &&
                        !moderationState.isSilenced(sessionRoomId = session, memberId = member)
                }.associate { (member, x, y) -> member.toString() to (x to y) }
        var participants = roster[session]?.takeIf { it.room == room }?.participants
        if (participants == null || ticks % listEveryTicks == 0L) {
            participants = liveKit.listParticipants(room)
            // Only publish the listing while the session still runs in the room it was taken for.
            if (proximityState.activeOf(session)?.livekitRoom == room) roster[session] = Roster(room = room, participants = participants)
            var removed = 0
            for (p in participants) {
                if (p.identity !in eligible) {
                    try {
                        liveKit.removeParticipant(room = room, identity = p.identity)
                        removed++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // counted below at most; the next listing tries again
                    }
                }
            }
            if (removed > 0) logger.debug { "encounter proximity: $removed ineligible participants removed" }
        }
        val connected = participants.filter { it.identity in eligible }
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
        val live = participants.flatMapTo(HashSet()) { p -> p.tracks.filter { it.source == MICROPHONE }.map { it.sid } }
        var failed = 0
        for (call in planner.plan(session = session, listeners = listeners, sources = sources, liveTracks = live)) {
            try {
                liveKit.updateSubscriptions(room = room, identity = call.listener, trackSids = call.trackSids, subscribe = call.subscribe)
                planner.confirm(call)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
            }
        }
        if (failed > 0) logger.warn { "encounter proximity: $failed subscription calls failed" }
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
        return EncounterProximityStateDto(active = true, epoch = activation.current.epoch)
    }

    /** Switches the session off and deletes its room (best effort). Idempotent. */
    suspend fun deactivateAndDelete(sessionRoomId: Uuid) {
        val room = proximityState.clear(sessionRoomId)
        planner.forget(sessionRoomId)
        roster.remove(sessionRoomId)
        if (room != null) deleteRoomBestEffort(room)
    }

    /** Drops every switched-on session that is not in [open] (called by the poller); their rooms are deleted. */
    suspend fun retainOnly(open: Set<Uuid>) {
        val gone = proximityState.all().map { it.sessionRoomId }.filter { it !in open }
        for (id in gone) deactivateAndDelete(id)
    }

    /** Deletes proximity rooms nobody switched on (a restart forgets the state, the room outlives it at most until this sweep). */
    suspend fun sweepOrphans() {
        if (!liveKitEnabled) return
        try {
            val known = proximityState.all().mapTo(HashSet()) { it.livekitRoom }
            val orphans = liveKit.listRooms().map { it.name }.filter { proximityState.isProximityRoomName(it) && it !in known }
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
            liveKit.deleteRoom(roomName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "encounter proximity: a channel could not be deleted (${e::class.simpleName})" }
        }
    }

    private companion object {
        const val MICROPHONE = "MICROPHONE"
        const val AUDIO = "AUDIO"
        const val ROOM_MAX_PARTICIPANTS = 25
        const val ROOM_EMPTY_TIMEOUT_SECONDS = 60
    }
}
