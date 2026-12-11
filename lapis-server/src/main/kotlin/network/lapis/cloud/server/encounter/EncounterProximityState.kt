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

    /** One switched-on session: the opaque [epoch] and the name of the proximity room. */
    data class Active(
        val sessionRoomId: Uuid,
        val epoch: String,
        val livekitRoom: String,
        /** The name of the MAIN room of the session (no person in it); lets the coordinator announce an automatic switch-off. */
        val mainRoom: String,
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
                )
            active[sessionRoomId] = next
            Activation(current = next, previousRoom = previous?.livekitRoom)
        }

    /** Switches [sessionRoomId] off; returns what was active (its room is to be deleted) or `null`. */
    fun deactivate(sessionRoomId: Uuid): Active? = synchronized(lock) { active.remove(sessionRoomId) }

    /** Switches [sessionRoomId] off only if it still runs in the activation with [epoch] (a newer activation is left alone). */
    fun deactivateIfEpoch(
        sessionRoomId: Uuid,
        epoch: String,
    ): Active? =
        synchronized(lock) {
            if (active[sessionRoomId]?.epoch == epoch) active.remove(sessionRoomId) else null
        }

    fun activeOf(sessionRoomId: Uuid): Active? = synchronized(lock) { active[sessionRoomId] }

    /** All switched-on sessions (a copy). */
    fun all(): List<Active> = synchronized(lock) { active.values.toList() }

    /** Drops every session NOT in [open]; returns the rooms to delete. */
    fun retainOnly(open: Set<Uuid>): List<String> =
        synchronized(lock) {
            val gone = active.keys.filter { it !in open }
            gone.mapNotNull { active.remove(it)?.livekitRoom }
        }

    /** Same as [deactivate], returning only the room name. */
    fun clear(sessionRoomId: Uuid): String? = deactivate(sessionRoomId)?.livekitRoom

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
        private const val SECRET_BYTES = 32
        private const val EPOCH_LENGTH = 16
        private const val ROOM_HEX_LENGTH = 24
        private const val HMAC_ALGORITHM = "HmacSHA256"
    }
}
