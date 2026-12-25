package network.lapis.cloud.server.security

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.messaging.MessagingEventTrigger
import network.lapis.cloud.server.push.PushDeviceStore
import network.lapis.cloud.shared.domain.LoginMethod
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** V1.9.392 (PERF-05): `last_used_at` is refreshed only when older than this; it is therefore the resolution of every reader. */
internal val LAST_USED_TOUCH_INTERVAL: Duration = 60.seconds

internal fun lastUsedTouchCutoff(now: LocalDateTime): LocalDateTime =
    (now.toInstant(TimeZone.UTC) - LAST_USED_TOUCH_INTERVAL).toLocalDateTime(TimeZone.UTC)

/** Strictly older than the cutoff, or never used; exactly [LAST_USED_TOUCH_INTERVAL] old is not stale. */
internal fun needsTouch(
    lastUsedAt: LocalDateTime?,
    now: LocalDateTime,
): Boolean = lastUsedAt == null || lastUsedAt < lastUsedTouchCutoff(now)

/** Hashes per `IN (...)` statement of [SessionStore.activeMemberSessionHashesReadOnly]. */
private const val SESSION_HASH_CHUNK = 500

/**
 * Server-side, DB-persisted, revocable session store (V0.7.1 Authentifizierung) — replaces the
 * `X-Member-Id` stand-in with real login sessions. See `22-session.kuml.kts` file header for the
 * full domain model and the "session vs. stateless JWT" rationale (auditability/revocability
 * first-class in this codebase, same reasoning as the V0.5.3 GoBD audit-log chain).
 *
 * **Only a hash of the token is ever stored** — [SessionTable.tokenHash] is
 * [SessionTokens.hash] of the raw token, computed fresh on every [createSession]/[resolve]/
 * [revoke] call. The raw, bearer-usable token exists only transiently in memory and in the
 * client's cookie/Authorization header — a leaked database (backup, replica, SQL-injection read)
 * can never be replayed as a live session.
 *
 * **No scheduler exists in this codebase** (see CLAUDE.md kUML-Repo-Konventionen) — [purgeExpired]
 * therefore piggybacks opportunistically on [createSession] (the hottest session-table write path)
 * with a low, fixed probability, rather than requiring a cron job. This bounds row growth without
 * adding an out-of-process dependency; it also means expired-but-unpurged rows may briefly linger,
 * which is harmless since [resolve] already excludes them by `expiresAt`.
 */
object SessionStore {
    /** Documented tunable — how long a freshly issued session stays valid without being used. */
    val SESSION_TTL: Duration = 8.hours

    /** Probability [createSession] also runs [purgeExpired] — see class KDoc "No scheduler exists". */
    private const val PURGE_PROBABILITY = 0.01

    data class IssuedSession(
        val rawToken: String,
        val expiresAt: LocalDateTime,
    )

    /** Session without a login stamp (tests, tooling). Production login routes use the overload with a [LoginMethod]. */
    fun createSession(memberId: Uuid): IssuedSession = createSession(memberId = memberId, loginMethod = null)

    /**
     * Issues and persists a brand-new session for [memberId] — always a fresh [SessionTokens.newRawToken] (see [SessionTokens] KDoc "session-fixation"), never a client-supplied value.
     *
     * V1.9.207: when [loginMethod] is given, `account.last_login_at/_method` are stamped in the SAME transaction (atomic with the session).
     * Only the three login routes pass it (enforced by `LoginMethodStampTripwireTest`); [resolve], [touch]-style bookkeeping, refresh and
     * logout never write it, and no audit entry is created.
     */
    fun createSession(
        memberId: Uuid,
        loginMethod: LoginMethod?,
    ): IssuedSession {
        val rawToken = SessionTokens.newRawToken()
        val now = nowLocalDateTime()
        val expiresAt = (now.toInstant(TimeZone.UTC) + SESSION_TTL).toLocalDateTime(TimeZone.UTC)
        transaction {
            SessionTable.insert {
                it[id] = Uuid.random()
                it[tokenHash] = SessionTokens.hash(rawToken)
                it[SessionTable.memberId] = memberId
                it[createdAt] = now
                it[SessionTable.expiresAt] = expiresAt
                it[lastUsedAt] = null
                it[revokedAt] = null
            }
            if (loginMethod != null) {
                AccountTable.update({ AccountTable.memberId eq memberId }) {
                    it[lastLoginAt] = now
                    it[lastLoginMethod] = loginMethod
                }
            }
        }
        if (Random.nextDouble() < PURGE_PROBABILITY) {
            runCatching { purgeExpired() }
                .onFailure { logger.warn(it) { "Opportunistic expired-session purge failed (non-fatal)" } }
        }
        return IssuedSession(rawToken = rawToken, expiresAt = expiresAt)
    }

    /**
     * Resolves [rawToken] to the [CurrentMember] it authenticates, or `null` if the token is
     * unknown, revoked, or expired. On a hit, also "touches" [SessionTable.lastUsedAt] to `now` —
     * best-effort session-activity bookkeeping, not itself security-relevant. V1.9.392 (PERF-05): only when the stored value is older
     * than [LAST_USED_TOUCH_INTERVAL], so the column (and every reader of it) has a resolution of 60 s. The `UPDATE` repeats the staleness
     * condition, so of several concurrent requests of one session only one writes.
     */
    fun resolve(rawToken: String): CurrentMember? {
        val tokenHash = SessionTokens.hash(rawToken)
        val now = nowLocalDateTime()
        return transaction {
            val row =
                (SessionTable innerJoin MemberTable innerJoin AccountTable)
                    .selectAll()
                    .where {
                        (SessionTable.tokenHash eq tokenHash) and
                            SessionTable.revokedAt.isNull() and
                            (SessionTable.expiresAt greater now)
                    }.singleOrNull() ?: return@transaction null

            if (needsTouch(lastUsedAt = row[SessionTable.lastUsedAt], now = now)) {
                val cutoff = lastUsedTouchCutoff(now)
                SessionTable.update({
                    (SessionTable.tokenHash eq tokenHash) and
                        (SessionTable.lastUsedAt.isNull() or (SessionTable.lastUsedAt less cutoff))
                }) {
                    it[lastUsedAt] = now
                }
            }

            // V0.8.2 OIDC-Gastzugang-Federation / V0.11.0: MemberTable is already joined above (no
            // extra query) -- status is a free byproduct of that join, see CurrentMember KDoc.
            AccountRights.currentMember(row = row, status = row[MemberTable.status])
        }
    }

    /**
     * V1.9.382 -- the same predicate as [resolve], by the token HASH, but WITHOUT touching [SessionTable.lastUsedAt]. For the live-signal stream:
     * its heartbeat would otherwise mark every open tab as permanently active (and write one row per stream every 25 s), which would falsify the
     * online-session counts. Must run on its own (opens a transaction).
     */
    fun resolveReadOnlyByHash(tokenHash: String): CurrentMember? {
        val now = nowLocalDateTime()
        return transaction {
            val row =
                (SessionTable innerJoin MemberTable innerJoin AccountTable)
                    .selectAll()
                    .where {
                        (SessionTable.tokenHash eq tokenHash) and
                            SessionTable.revokedAt.isNull() and
                            (SessionTable.expiresAt greater now)
                    }.singleOrNull() ?: return@transaction null
            AccountRights.currentMember(row = row, status = row[MemberTable.status])
        }
    }

    /**
     * V1.9.392 (PERF-13) -- the read-only batch check of the stream sweep: those of [hashes] whose session authenticates right now AND whose
     * member is ACTIVE. Same predicate as [resolveReadOnlyByHash], never writes. Needs an open transaction (the sweep reads the group chat
     * switch in the same one).
     */
    fun activeMemberSessionHashesReadOnly(hashes: Collection<String>): Set<String> {
        check(TransactionManager.currentOrNull() != null) { "activeMemberSessionHashesReadOnly needs an open transaction" }
        val now = nowLocalDateTime()
        return hashes
            .chunked(SESSION_HASH_CHUNK)
            .flatMap { chunk ->
                (SessionTable innerJoin MemberTable innerJoin AccountTable)
                    .select(SessionTable.tokenHash)
                    .where {
                        (SessionTable.tokenHash inList chunk) and
                            SessionTable.revokedAt.isNull() and
                            (SessionTable.expiresAt greater now) and
                            (MemberTable.status eq MemberStatus.ACTIVE)
                    }.map { it[SessionTable.tokenHash] }
            }.toSet()
    }

    /** Revokes the session identified by [rawToken]. Idempotent: an unknown or already-revoked token is a silent no-op, never an error (logout must always succeed from the caller's point of view). */
    fun revoke(rawToken: String) {
        val tokenHash = SessionTokens.hash(rawToken)
        val now = nowLocalDateTime()
        transaction {
            val predicate = (SessionTable.tokenHash eq tokenHash) and SessionTable.revokedAt.isNull()
            // V1.9.379: logout also removes the devices registered in this session.
            val ids = SessionTable.select(SessionTable.id).where { predicate }.map { it[SessionTable.id] }
            SessionTable.update({ predicate }) { it[revokedAt] = now }
            PushDeviceStore.deleteForSessionsInTx(ids)
        }
        // V1.9.388: an open password confirmation of this session ends with it.
        StepUpGrants.shared.revokeSession(tokenHash)
        // V1.9.382: the live-signal stream of this session ends with it.
        MessagingEventTrigger.closeSessionStream(tokenHash)
    }

    /**
     * Revokes every still-live session belonging to [memberId], except the one hashing to
     * [exceptRawToken] (if given) — used by [AuthService.changePassword][network.lapis.cloud.server.rpc.AuthService.changePassword]
     * so a password change kicks every OTHER device/session out while the caller's own current
     * session stays valid.
     *
     * @return the number of sessions actually revoked by THIS call. Welle V1.4.9 -- was previously
     * `Unit`, even though Exposed's own `update` already returns the affected row count. The
     * admin-password-reset receipt (`network.lapis.cloud.shared.domain.TemporaryPasswordResultDto
     * .revokedSessionCount`) reports this REAL number to the operator instead of a guess. Every one
     * of the seven pre-existing call sites ignores the return value, so this signature change is
     * source-compatible.
     *
     * Security/consistency fix (Welle V1.4.9 review round) -- the `UPDATE` now also requires
     * `expiresAt greater now`, matching [countActiveForMember]'s own "still-live" definition
     * exactly. Without this, an already-EXPIRED-but-not-yet-[purgeExpired]d row (`revokedAt IS
     * NULL`, `expiresAt` in the past) was included in the raw update count here but excluded from
     * [countActiveForMember]'s preflight tally -- the admin-password-reset dialog could show "no
     * active session" in the preflight and then "N session(s) ended" in the very same receipt a
     * moment later, two contradictory numbers for what the operator reasonably reads as the same
     * fact. Every one of the seven pre-existing call sites already treats "expired" and "revoked"
     * as equally inert for authentication purposes (see [resolve]), so narrowing which rows get an
     * explicit `revokedAt` stamp here changes no caller's effective behavior -- an unstamped
     * expired row still authenticates nobody, and [purgeExpired] hard-deletes it regardless.
     */
    fun revokeAllForMember(
        memberId: Uuid,
        exceptRawToken: String? = null,
    ): Int {
        val now = nowLocalDateTime()
        val exceptHash = exceptRawToken?.let { SessionTokens.hash(it) }
        return transaction {
            val base =
                (SessionTable.memberId eq memberId) and
                    SessionTable.revokedAt.isNull() and
                    (SessionTable.expiresAt greater now)
            val predicate = if (exceptHash != null) base and (SessionTable.tokenHash neq exceptHash) else base
            // V1.9.379: the devices registered in these sessions go with them, in the same transaction.
            val ids = SessionTable.select(SessionTable.id).where { predicate }.map { it[SessionTable.id] }
            val revoked = SessionTable.update({ predicate }) { it[revokedAt] = now }
            PushDeviceStore.deleteForSessionsInTx(ids)
            revoked
        }.also {
            // V1.9.388: a password change / peer action also drops every open password confirmation of the member (including the caller's own).
            StepUpGrants.shared.revokeMember(memberId)
            MessagingEventTrigger.closeMemberStreams(memberId = memberId, exceptSessionTokenHash = exceptHash)
        }
    }

    /** V1.9.379 -- the id of the still-live session of [rawToken], or `null` if it is unknown, revoked or expired. */
    fun sessionIdOf(rawToken: String): Uuid? {
        val tokenHash = SessionTokens.hash(rawToken)
        val now = nowLocalDateTime()
        return transaction {
            SessionTable
                .select(SessionTable.id)
                .where {
                    (SessionTable.tokenHash eq tokenHash) and
                        SessionTable.revokedAt.isNull() and
                        (SessionTable.expiresAt greater now)
                }.singleOrNull()
                ?.get(SessionTable.id)
        }
    }

    /**
     * Welle V1.4.9 -- the number of currently LIVE sessions (neither revoked nor expired) belonging
     * to [memberId]. Deliberately `expiresAt greater now`, unlike the plain `revokedAt IS NULL`
     * count `MemberAdministrationTest.activeSessionCount` uses for its own assertions: an already
     * EXPIRED session was never "ended" by a revocation, it already was one.
     */
    fun countActiveForMember(memberId: Uuid): Int {
        val now = nowLocalDateTime()
        return transaction {
            SessionTable
                .selectAll()
                .where {
                    (SessionTable.memberId eq memberId) and
                        SessionTable.revokedAt.isNull() and
                        (SessionTable.expiresAt greater now)
                }.count()
                .toInt()
        }
    }

    /** Hard-deletes every session row whose [SessionTable.expiresAt] is already in the past. Returns the number of rows deleted. Safe to call at any time — expired rows carry no live authorization. */
    fun purgeExpired(): Int {
        val now = nowLocalDateTime()
        return transaction {
            PushDeviceStore.deleteForExpiredSessionsInTx(now)
            SessionTable.deleteWhere { SessionTable.expiresAt less now }
        }
    }

    /** The [SessionTable.expiresAt] of the still-live session hashing to [rawToken], or `null` if it is unknown/revoked/expired — used by [network.lapis.cloud.server.rpc.AuthService.getSessionInfo] to report an accurate expiry. */
    fun expiresAtOf(rawToken: String): LocalDateTime? {
        val tokenHash = SessionTokens.hash(rawToken)
        val now = nowLocalDateTime()
        return transaction {
            SessionTable
                .selectAll()
                .where {
                    (SessionTable.tokenHash eq tokenHash) and
                        SessionTable.revokedAt.isNull() and
                        (SessionTable.expiresAt greater now)
                }.singleOrNull()
                ?.get(SessionTable.expiresAt)
        }
    }

    /** Best-effort placeholder expiry ("now + [SESSION_TTL]") for the rare case a caller was resolved via the test-only trusted-header fallback (see [AuthTestMode]), which has no real [SessionTable] row at all. */
    fun placeholderExpiry(): LocalDateTime {
        val now = nowLocalDateTime()
        return (now.toInstant(TimeZone.UTC) + SESSION_TTL).toLocalDateTime(TimeZone.UTC)
    }

    private fun nowLocalDateTime(): LocalDateTime = DbClock.nowLocalDateTime(TimeZone.UTC)
}
