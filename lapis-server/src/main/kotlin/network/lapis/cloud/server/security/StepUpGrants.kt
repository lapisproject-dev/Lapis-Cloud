package network.lapis.cloud.server.security

import network.lapis.cloud.shared.domain.StepUpPurpose
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * V1.9.388 -- the password confirmations ("step-up") of consequential administration functions (backup; V1.9.403 federation), kept in memory: a confirmation lives 120 seconds, so a
 * restart simply invalidates open ones (fail-closed, nothing to persist). A grant is bound to the session (only its HASH is used as the
 * key, never the raw token), the member and ONE [StepUpPurpose]; [consume] takes it exactly once.
 *
 * A session holds at most one grant (a new one replaces the old). The map is capped at [maxEntries]; expired grants are swept on insert.
 */
class StepUpGrants(
    private val ttl: Duration = 120.seconds,
    private val clock: Clock = Clock.System,
    private val maxEntries: Int = 10_000,
) {
    private data class Grant(
        val memberId: Uuid,
        val purpose: StepUpPurpose,
        val expiresAt: Instant,
        val subject: String?,
    )

    private val grants = ConcurrentHashMap<String, Grant>()

    /** Stores a grant for the session (replacing any earlier one of that session). Returns `false` only when the store is full of live grants. */
    fun grant(
        sessionTokenHash: String,
        memberId: Uuid,
        purpose: StepUpPurpose,
        subject: String? = null,
    ): Boolean {
        val now = clock.now()
        if (grants.size >= maxEntries) grants.entries.removeIf { it.value.expiresAt <= now }
        if (grants.size >= maxEntries && !grants.containsKey(sessionTokenHash)) return false
        grants[sessionTokenHash] = Grant(memberId = memberId, purpose = purpose, expiresAt = now + ttl, subject = subject)
        return true
    }

    /**
     * Atomically takes the grant of the session: `true` only when it exists, is not expired and matches member, purpose AND subject (V1.9.403: the
     * object the confirmation is about, `null` for actions without one). A grant of the
     * session is ALWAYS removed by this call, also on a mismatch -- one confirmation is one attempt.
     */
    fun consume(
        sessionTokenHash: String,
        memberId: Uuid,
        purpose: StepUpPurpose,
        subject: String? = null,
    ): Boolean {
        val taken = grants.remove(sessionTokenHash) ?: return false
        return taken.memberId == memberId && taken.purpose == purpose && taken.subject == subject && taken.expiresAt > clock.now()
    }

    /** Like [consume], but the one grant of the session may carry any of [purposes] (still removed in every case, single use). */
    fun consumeAny(
        sessionTokenHash: String,
        memberId: Uuid,
        purposes: Set<StepUpPurpose>,
    ): Boolean {
        val taken = grants.remove(sessionTokenHash) ?: return false
        return taken.memberId == memberId && taken.purpose in purposes && taken.subject == null && taken.expiresAt > clock.now()
    }

    fun revokeSession(sessionTokenHash: String) {
        grants.remove(sessionTokenHash)
    }

    fun revokeMember(memberId: Uuid) {
        grants.entries.removeIf { it.value.memberId == memberId }
    }

    internal fun size(): Int = grants.size

    companion object {
        /** The process-wide instance (the RPC facades and routes are rebuilt per request; logout and password changes must reach it). */
        val shared = StepUpGrants()
    }
}
