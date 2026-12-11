package network.lapis.cloud.server.encounter

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.uuid.Uuid

/**
 * Welle V1.9.362 -- which encounter sessions currently have "Hoeren in der Naehe" switched on, and which LiveKit room carries it.
 *
 * Memory only, never persisted: a server restart switches the function off (the coordinator deletes orphaned rooms). Every activation creates
 * a NEW room with a name nobody can guess ([roomSecret] HMAC), so a microphone that was open in an earlier activation is structurally closed:
 * nobody carries anything into the new room. One monitor, no suspend call, no transaction, no person in here -- only session and room names.
 */
class EncounterProximityState(
    private val roomSecret: ByteArray = SecureRandom().let { rng -> ByteArray(SECRET_BYTES).also { rng.nextBytes(it) } },
) {
    private val lock = Any()
    private val active = HashMap<Uuid, Active>()

    /**
     * V1.9.366: the generation counter that orders every state change (activate, deactivate, clear, retain). One counter for all sessions is
     * enough (per session it is strictly increasing). Seeded from the wall clock so that it stays practically monotonic across a restart --
     * which assumes a wall clock that does not run backwards between two runs. Bumped under [lock] only.
     */
    private var generation: Long = System.currentTimeMillis() * GENERATION_SEED_FACTOR

    /** One switched-on session: the opaque [epoch] and the name of the proximity room. */
    data class Active(
        val sessionRoomId: Uuid,
        val epoch: String,
        val livekitRoom: String,
        /** The name of the MAIN room of the session (no person in it); lets the coordinator announce an automatic switch-off. */
        val mainRoom: String,
        /** V1.9.366: the generation of THIS activation. */
        val generation: Long = 0,
    )

    /** V1.9.366: the result of a switch-off: what was active (if anything) and the generation allocated to the "off" ATOMICALLY with it. */
    data class Deactivated(
        val active: Active?,
        val generation: Long,
    )

    /** V1.9.366: the result of [clear]: the room to delete (if the session was on) and the generation of the "off". */
    data class Cleared(
        val room: String?,
        val generation: Long,
    )

    /** [current] is the new activation; [previousRoom] is the room of an activation it replaced (to be deleted), if any. `null` result = full. */
    data class Activation(
        val current: Active,
        val previousRoom: String?,
    )

    fun activate(
        sessionRoomId: Uuid,
        mainRoom: String,
    ): Activation? =
        synchronized(lock) {
            val previous = active[sessionRoomId]
            if (previous == null && active.size >= MAX_SESSIONS) return@synchronized null
            val epoch =
                Uuid
                    .random()
                    .toString()
                    .replace("-", "")
                    .take(EPOCH_LENGTH)
            val next =
                Active(
                    sessionRoomId = sessionRoomId,
                    epoch = epoch,
                    livekitRoom = roomNameOf(mainRoom = mainRoom, epoch = epoch),
                    mainRoom = mainRoom,
                    generation = ++generation,
                )
            active[sessionRoomId] = next
            Activation(current = next, previousRoom = previous?.livekitRoom)
        }

    /** Switches [sessionRoomId] off. [Deactivated.active] is what was on (its room is to be deleted) or `null`; the generation is always new. */
    fun deactivate(sessionRoomId: Uuid): Deactivated =
        synchronized(lock) {
            val removed = active.remove(sessionRoomId)
            Deactivated(active = removed, generation = ++generation)
        }

    /** Switches [sessionRoomId] off only if it still runs in the activation with [epoch] (a newer activation is left alone: `null`). */
    fun deactivateIfEpoch(
        sessionRoomId: Uuid,
        epoch: String,
    ): Deactivated? =
        synchronized(lock) {
            if (active[sessionRoomId]?.epoch ==
                epoch
            ) {
                Deactivated(active = active.remove(sessionRoomId), generation = ++generation)
            } else {
                null
            }
        }

    /** The generation of the latest state change (for a state read that is consistent with [activeOf]). */
    fun generationNow(): Long = synchronized(lock) { generation }

    /** The state of [sessionRoomId] and the generation read in ONE step (never an "on" paired with an older generation). */
    fun stateOf(sessionRoomId: Uuid): Pair<Active?, Long> = synchronized(lock) { active[sessionRoomId] to generation }

    fun activeOf(sessionRoomId: Uuid): Active? = synchronized(lock) { active[sessionRoomId] }

    /** All switched-on sessions (a copy). */
    fun all(): List<Active> = synchronized(lock) { active.values.toList() }

    /** Drops every session NOT in [open]; returns the rooms to delete. */
    fun retainOnly(open: Set<Uuid>): List<String> =
        synchronized(lock) {
            val gone = active.keys.filter { it !in open }
            if (gone.isNotEmpty()) generation++
            gone.mapNotNull { active.remove(it)?.livekitRoom }
        }

    /** Same as [deactivate], returning the room name and the generation of the "off". */
    fun clear(sessionRoomId: Uuid): Cleared =
        deactivate(sessionRoomId).let { Cleared(room = it.active?.livekitRoom, generation = it.generation) }

    /** `true` if [name] could be a proximity room name (the prefix test the orphan sweep uses). */
    fun isProximityRoomName(name: String): Boolean = name.startsWith(ROOM_PREFIX)

    private fun roomNameOf(
        mainRoom: String,
        epoch: String,
    ): String {
        // A new Mac per call: javax.crypto.Mac is not thread-safe.
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(roomSecret, HMAC_ALGORITHM))
        val digest = mac.doFinal("$mainRoom:$epoch".toByteArray(Charsets.UTF_8))
        return ROOM_PREFIX + digest.joinToString("") { "%02x".format(it) }.take(ROOM_HEX_LENGTH)
    }

    companion object {
        const val ROOM_PREFIX = "enc-prox-"
        const val MAX_SESSIONS = 64
        private const val GENERATION_SEED_FACTOR = 1000L
        private const val SECRET_BYTES = 32
        private const val EPOCH_LENGTH = 16
        private const val ROOM_HEX_LENGTH = 24
        private const val HMAC_ALGORITHM = "HmacSHA256"
    }
}
