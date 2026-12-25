package network.lapis.cloud.server.encounter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import network.lapis.cloud.server.conference.LiveKitAdminClient
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.server.conference.LiveKitParticipantInfo
import network.lapis.cloud.server.conference.LiveKitTrackInfo
import network.lapis.cloud.server.conference.tableParticipantPermission
import network.lapis.cloud.server.ops.ManagedBackgroundTask
import network.lapis.cloud.server.ops.ManagedPoller
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.server.ops.pollerScope
import network.lapis.cloud.shared.domain.ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

// Privacy rule of this file (Art. 9 GDPR): the logs name counts and exception classes only -- never a member id, identity, table or room id.
private val logger = KotlinLogging.logger {}

/** LiveKit's name of the one track source a table participant may publish. */
private const val MICROPHONE_SOURCE = "MICROPHONE"

/** V1.9.365: LiveKit's name of the camera source (a video bubble). */
private const val CAMERA_SOURCE = "CAMERA"

/**
 * Welle V1.9.80 -- defence in depth for the table audio rooms (the primary protection is the room rotation of [EncounterTableState]).
 * Runs every [intervalSeconds] and never throws:
 *
 * - **(a)** one `listRooms` per tick: every `lc-et-*` room that is not the current room of a table (phantom rooms, rooms orphaned by a
 *   restart or a failed rotation, rooms re-created by a stale token) is deleted.
 * - **(b)** per live table room: `listParticipants`. The table is ROTATED (not just a participant removed -- a removed client with a
 *   refreshed token could walk back in) when somebody is connected who is not assigned there, holds a track that is not the microphone
 *   (camera or screen, in case LiveKit does not enforce `canPublishSources`), or may publish / publishes in a quieted table.
 *   V1.9.365: a CAMERA track is allowed only for an identity whose current token carries `camera` (a grant of [EncounterTableState]); any other
 *   camera, and any screen share or unknown source, rotates the table. A permitted camera whose REPORTED size exceeds the bubble limit (or that uses
 *   simulcast) is muted once (strike 1), then barred and stripped of the camera permission (strike 2); if it keeps sending, the grant check rotates the table.
 * - **(c)** lifts quiets whose five minutes are up (rotation, so the members get a publishing token again).
 *
 * If LiveKit is unreachable only a warning WITHOUT ids is logged.
 */
class EncounterTableReconciler(
    private val liveKitAdminClient: LiveKitAdminClient,
    private val tableState: EncounterTableState,
    private val liveKitEnabled: Boolean,
    private val moderationState: EncounterModerationState? = null,
    private val intervalSeconds: Long = 5,
    private val clock: () -> Instant = { Clock.System.now() },
) {
    private var job: Job? = null

    private val scope = pollerScope("EncounterTableReconciler")
    private val liveness = PollerLiveness(name = "EncounterTableReconciler", expectedInterval = { intervalSeconds.seconds })
    internal val managed: ManagedBackgroundTask =
        ManagedPoller(taskName = "EncounterTableReconciler", scope = scope, liveness = liveness) { stop() }

    fun start() {
        if (!liveKitEnabled || job?.isActive == true) return
        job = scope.launchPollerLoop(liveness = liveness, interval = { intervalSeconds.seconds }) { tick() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** One full run. Never throws. */
    suspend fun tick() {
        if (!liveKitEnabled) return
        try {
            val now = clock()
            val expired = tableState.expireQuiet(now)
            if (expired.isNotEmpty()) EncounterTableRooms.apply(liveKit = liveKitAdminClient, rotations = expired)
            // Order matters: LiveKit's rooms FIRST, the state afterwards. A table that is created in between (state first, then the room)
            // is then in `active` as well; the other order would delete the room of somebody who has just sat down as an "orphan".
            val live = liveKitAdminClient.listRooms().map { it.name }.filter { it.startsWith(ENCOUNTER_TABLE_ROOM_PREFIX) }
            val active = tableState.activeRooms(now)
            val orphans = live.filter { it !in active }
            if (orphans.isNotEmpty()) {
                EncounterTableRooms.deleteAll(liveKit = liveKitAdminClient, rooms = orphans)
                logger.info { "encounter tables: ${orphans.size} orphaned table room(s) deleted" }
            }
            var rotated = 0
            active.keys.filter { it in live }.forEach { room ->
                val participants = liveKitAdminClient.listParticipants(room)
                // The Twirp calls take time: judge against the state of NOW, not of the start of the tick (somebody may have sat down since;
                // a room that is not current any more is none of our business -- the rotation that replaced it deleted it).
                val expected = tableState.activeRooms(clock())[room] ?: return@forEach
                if (participants.any { violates(participant = it, expected = expected) }) {
                    tableState.rotateRoom(room)?.let {
                        EncounterTableRooms.apply(liveKit = liveKitAdminClient, rotations = listOf(it))
                        rotated++
                    }
                } else {
                    shrinkOversizedCameras(room = room, participants = participants, expected = expected)
                }
            }
            if (rotated > 0) logger.info { "encounter tables: $rotated table room(s) rotated by the reconciler" }
        } catch (e: LiveKitAdminException) {
            logger.warn { "encounter tables: LiveKit is not reachable -- skipping the reconciliation" }
        } catch (e: Exception) {
            logger.error { "encounter tables: the reconciliation failed (${e::class.simpleName})" }
        }
    }

    /**
     * V1.9.365: a PERMITTED camera that reports more than [ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX] or uses simulcast is muted (strike 1); the
     * second strike bars the person from the camera (the grant is removed, so the next tick rotates if they keep sending) and takes the camera
     * permission away. Logs name counts only.
     */
    private suspend fun shrinkOversizedCameras(
        room: String,
        participants: List<LiveKitParticipantInfo>,
        expected: EncounterTableState.ActiveRoom,
    ) {
        var muted = 0
        var barred = 0
        participants.forEach { participant ->
            val oversized = participant.tracks.filter { it.source.equals(CAMERA_SOURCE, ignoreCase = true) && !it.muted && isOversized(it) }
            if (oversized.isEmpty()) return@forEach
            // One strike per person and tick, however many oversized camera tracks they hold.
            when (tableState.cameraStrike(roomName = room, identity = participant.identity)) {
                0 -> Unit
                1 -> {
                    // The strike only stands if the mute really happened; otherwise the next tick would bar somebody who was never muted.
                    try {
                        oversized.forEach { track ->
                            liveKitAdminClient.muteCameraTrack(room = room, identity = participant.identity, trackSid = track.sid)
                        }
                        muted += oversized.size
                    } catch (e: LiveKitAdminException) {
                        tableState.cameraStrikeRevert(roomName = room, identity = participant.identity)
                        logger.warn { "encounter tables: muting an oversized camera track failed -- the strike is withdrawn" }
                    } catch (e: IllegalArgumentException) {
                        tableState.cameraStrikeRevert(roomName = room, identity = participant.identity)
                        logger.warn { "encounter tables: an oversized camera track has an invalid sid -- the strike is withdrawn" }
                    }
                }
                else -> {
                    tableState.barCamera(roomName = room, identity = participant.identity)
                    liveKitAdminClient.updateParticipantPermission(
                        room = room,
                        identity = participant.identity,
                        permission = tableParticipantPermission(canPublish = expected.publishAllowed, cameraAllowed = false),
                    )
                    barred++
                }
            }
        }
        if (muted > 0 || barred > 0) logger.info { "encounter tables: $muted oversized camera track(s) muted, $barred camera(s) barred" }
    }

    private fun isOversized(track: LiveKitTrackInfo): Boolean =
        track.width > ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX || track.height > ENCOUNTER_VIDEO_BUBBLE_MAX_DIMENSION_PX || track.simulcast

    private fun silencedIdentities(sessionRoomId: Uuid): Set<String> = moderationState?.silencedIdentities(sessionRoomId).orEmpty()

    private fun violates(
        participant: LiveKitParticipantInfo,
        expected: EncounterTableState.ActiveRoom,
    ): Boolean {
        if (participant.identity !in expected.identities) return true
        // A silenced person must not hold a microphone channel, even if a stale seat or token still lets them in.
        if (participant.identity in silencedIdentities(expected.sessionRoomId) &&
            (participant.permission?.canPublish == true || participant.tracks.isNotEmpty())
        ) {
            return true
        }
        // Screen share and every unknown source are never allowed; a camera only for an identity holding a grant (V1.9.365).
        if (participant.tracks.any {
                !it.source.equals(MICROPHONE_SOURCE, ignoreCase = true) &&
                    !it.source.equals(CAMERA_SOURCE, ignoreCase = true)
            }
        ) {
            return true
        }
        if (participant.tracks.any { it.source.equals(CAMERA_SOURCE, ignoreCase = true) } &&
            participant.identity !in expected.cameraIdentities
        ) {
            return true
        }
        if (!expected.publishAllowed && (participant.permission?.canPublish == true || participant.tracks.isNotEmpty())) return true
        return false
    }
}
