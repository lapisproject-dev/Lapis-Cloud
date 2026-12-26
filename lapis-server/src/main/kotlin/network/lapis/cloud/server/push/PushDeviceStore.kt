package network.lapis.cloud.server.push

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.forMemberUpdate
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.PushDeviceTable
import network.lapis.cloud.server.db.generated.PushOutboxTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.notice.NotificationSettings
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.PushDeviceDto
import network.lapis.cloud.shared.rpc.PushDeviceLimitReachedException
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.notInSubQuery
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.time.temporal.ChronoUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration
import kotlin.uuid.Uuid

/** V1.9.396 -- the bit of each category in `push_outbox.categories`. */
internal val NotificationCategory.pushBit: Int
    get() =
        when (this) {
            NotificationCategory.MESSAGES -> 1
            NotificationCategory.DECISIONS -> 2
            NotificationCategory.APPOINTMENTS -> 4
        }

internal const val DEFAULT_PUSH_TTL_SECONDS = 86_400

/** One claimed notification, everything the send needs (read in the claim transaction). */
internal class PushJob(
    val outboxId: Uuid,
    val deviceId: Uuid,
    val channel: String,
    val tokenSealed: String,
    val attempts: Int,
    /** V1.9.396 -- how long the push service may keep it, from `deliver_until`. */
    val ttlSeconds: Int = DEFAULT_PUSH_TTL_SECONDS,
)

internal fun LocalDateTime.plusPush(duration: Duration): LocalDateTime =
    toJavaLocalDateTime().plus(duration.toJavaDuration()).truncatedTo(ChronoUnit.MICROS).toKotlinLocalDateTime()

internal fun LocalDateTime.minusPush(duration: Duration): LocalDateTime =
    toJavaLocalDateTime().minus(duration.toJavaDuration()).truncatedTo(ChronoUnit.MICROS).toKotlinLocalDateTime()

/** What [PushDeviceStore.finishTransientInTx] did with the outbox row. [FENCED_OUT]: the claim was no longer current, nothing written. */
internal enum class TransientFinish { RETRY_SCHEDULED, GIVEN_UP, FENCED_OUT }

/**
 * V1.9.379 -- the ONLY writer of `push_device` and `push_outbox` (a tripwire test enforces it). Every function runs inside the caller's
 * `transaction {}`. Lock order where both tables are written: outbox first, then device.
 */
internal object PushDeviceStore {
    const val MAX_DEVICES_PER_MEMBER = 10
    const val MAX_ATTEMPTS = 5
    const val MAX_FAILURES = 5
    val RETRY_BACKOFF: List<Duration> = listOf(1.minutes, 5.minutes, 30.minutes, 30.minutes)
    val THROTTLE: Duration = 5.minutes
    val MAX_AGE: Duration = 24.hours
    val STALE_CLAIM: Duration = 2.minutes
    val STALE_DEVICE: Duration = 60.days

    private const val QUEUED = "QUEUED"
    private const val SENDING = "SENDING"
    private const val ENQUEUE_TRIES = 3
    private const val MIN_TTL_SECONDS = 60L

    fun tokenHash(token: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun tokenAad(deviceId: Uuid): String = "push_device:$deviceId:token_sealed"

    /**
     * Registers (or refreshes) a device. The member row lock serializes the count check. The same token of another member moves over: the
     * old row is removed without any notice to anybody (the browser belongs to whoever is logged in now).
     */
    fun registerInTx(
        memberId: Uuid,
        sessionId: Uuid,
        channel: String,
        label: PushDeviceLabel,
        token: String,
        box: SecretBox,
        now: LocalDateTime,
    ): Uuid {
        MemberTable
            .select(MemberTable.id)
            .where { MemberTable.id eq memberId }
            .forMemberUpdate()
            .toList()
        val hash = tokenHash(token)
        val existing = PushDeviceTable.selectAll().where { PushDeviceTable.tokenHash eq hash }.singleOrNull()
        if (existing != null && existing[PushDeviceTable.memberId] == memberId) {
            val id = existing[PushDeviceTable.id]
            PushDeviceTable.update({ PushDeviceTable.id eq id }) {
                it[PushDeviceTable.sessionId] = sessionId
                it[disabledAt] = null
                it[failureCount] = 0
            }
            return id
        }
        if (existing != null) deleteDevicesInTx(listOf(existing[PushDeviceTable.id]))
        // Devices of ended sessions are dead weight and must not count against the limit.
        deleteDevicesInTx(idsWhere((PushDeviceTable.memberId eq memberId) and (PushDeviceTable.sessionId notInSubQuery liveSessions(now))))
        val count = PushDeviceTable.selectAll().where { PushDeviceTable.memberId eq memberId }.count()
        if (count >= MAX_DEVICES_PER_MEMBER) throw PushDeviceLimitReachedException()
        val id = Uuid.random()
        PushDeviceTable.insert {
            it[PushDeviceTable.id] = id
            it[PushDeviceTable.memberId] = memberId
            it[PushDeviceTable.sessionId] = sessionId
            it[PushDeviceTable.channel] = channel
            it[PushDeviceTable.label] = label.name
            it[tokenSealed] = box.seal(plaintext = token, aad = tokenAad(id))
            it[tokenHash] = hash
            it[createdAt] = now
        }
        return id
    }

    /**
     * Only devices whose login session is still live: one of an ended session never receives anything, so it must not look switched on.
     * The row itself disappears with the next purge or registration.
     */
    fun listOwn(
        memberId: Uuid,
        currentSessionId: Uuid?,
        now: LocalDateTime = DbClock.nowLocalDateTime(),
    ): List<PushDeviceDto> =
        PushDeviceTable
            .selectAll()
            .where { (PushDeviceTable.memberId eq memberId) and (PushDeviceTable.sessionId inSubQuery liveSessions(now)) }
            .orderBy(PushDeviceTable.createdAt to SortOrder.DESC, PushDeviceTable.id to SortOrder.ASC)
            .map {
                PushDeviceDto(
                    id = it[PushDeviceTable.id].toString(),
                    label = it[PushDeviceTable.label],
                    createdAt = it[PushDeviceTable.createdAt],
                    lastSuccessAt = it[PushDeviceTable.lastSuccessAt],
                    isThisSession = it[PushDeviceTable.sessionId] == currentSessionId,
                    endpointHash = it[PushDeviceTable.tokenHash].takeIf { _ -> it[PushDeviceTable.channel] == "WEB" },
                    disabled = it[PushDeviceTable.disabledAt] != null,
                )
            }

    fun hasDevices(
        memberId: Uuid,
        now: LocalDateTime = DbClock.nowLocalDateTime(),
    ): Boolean =
        !PushDeviceTable
            .select(PushDeviceTable.id)
            .where { (PushDeviceTable.memberId eq memberId) and (PushDeviceTable.sessionId inSubQuery liveSessions(now)) }
            .limit(1)
            .empty()

    private fun liveSessions(now: LocalDateTime) =
        SessionTable
            .select(SessionTable.id)
            .where { SessionTable.revokedAt.isNull() and (SessionTable.expiresAt greater now) }

    /** `false` for an unknown or foreign id; the caller answers both like a success. */
    fun removeOwnInTx(
        memberId: Uuid,
        deviceId: Uuid,
    ): Boolean {
        val own = idsWhere((PushDeviceTable.id eq deviceId) and (PushDeviceTable.memberId eq memberId))
        deleteDevicesInTx(own)
        return own.isNotEmpty()
    }

    /** Outbox rows first, then the devices (no CASCADE). Returns (outbox rows, devices) deleted. */
    fun deleteDevicesInTx(deviceIds: Collection<Uuid>): Pair<Int, Int> {
        if (deviceIds.isEmpty()) return 0 to 0
        // One lock order everywhere: push_outbox rows before push_device rows (the finishers write the outbox row first, then the device).
        // 1. Delete the outbox rows (waits for finishers holding them). 2. Lock the device rows: a concurrent enqueue holds FOR KEY SHARE on
        // its device until it commits, so we wait for it. 3. Delete the outbox rows again to pick up what such an enqueue just committed;
        // otherwise the device DELETE would fail with a foreign-key violation and roll back a logout. 4. Delete the devices.
        val first = PushOutboxTable.deleteWhere { PushOutboxTable.deviceId inList deviceIds }
        // row-lock: FOR UPDATE (push_device delete; conflicts with the FOR KEY SHARE of a concurrent push_outbox insert, on purpose)
        PushDeviceTable
            .select(PushDeviceTable.id)
            .where { PushDeviceTable.id inList deviceIds }
            .orderBy(PushDeviceTable.id to SortOrder.ASC)
            .forUpdate()
            .toList()
        val second = PushOutboxTable.deleteWhere { PushOutboxTable.deviceId inList deviceIds }
        val outbox = first + second
        val devices = PushDeviceTable.deleteWhere { PushDeviceTable.id inList deviceIds }
        return outbox to devices
    }

    fun deleteForSessionsInTx(sessionIds: Collection<Uuid>) {
        if (sessionIds.isEmpty()) return
        deleteDevicesInTx(idsWhere(PushDeviceTable.sessionId inList sessionIds))
    }

    /** Devices bound to sessions that expired before [now] -- called right before those sessions are purged. */
    fun deleteForExpiredSessionsInTx(now: LocalDateTime) {
        val expired = SessionTable.select(SessionTable.id).where { SessionTable.expiresAt less now }
        deleteDevicesInTx(idsWhere(PushDeviceTable.sessionId inSubQuery expired))
    }

    fun deleteForMemberInTx(memberId: Uuid): Pair<Int, Int> = deleteDevicesInTx(idsWhere(PushDeviceTable.memberId eq memberId))

    /** Devices of dead sessions, and devices without a success (or, if never, without a registration) for 60 days. */
    fun purgeStaleInTx(now: LocalDateTime): Int {
        val live = liveSessions(now)
        val cutoff = now.minusPush(STALE_DEVICE)
        val stale =
            idsWhere(
                (PushDeviceTable.sessionId notInSubQuery live) or
                    (PushDeviceTable.lastSuccessAt less cutoff) or
                    (PushDeviceTable.lastSuccessAt.isNull() and (PushDeviceTable.createdAt less cutoff)),
            )
        return deleteDevicesInTx(stale).second
    }

    private fun idsWhere(predicate: Op<Boolean>): List<Uuid> =
        PushDeviceTable.select(PushDeviceTable.id).where { predicate }.map { it[PushDeviceTable.id] }

    // ---- outbox ----------------------------------------------------------------------------------------------------------------------

    /**
     * Enqueues one notification per enabled device of [memberId]; at most one open row per device. V1.9.396: a coalesced row collects the
     * categories (bit mask) and keeps the LATER `deliverUntil` (`null` = the default lifetime).
     */
    fun enqueueForMemberInTx(
        memberId: Uuid,
        now: LocalDateTime,
        category: NotificationCategory = NotificationCategory.MESSAGES,
        deliverUntil: LocalDateTime? = null,
    ) {
        PushDeviceTable
            .select(PushDeviceTable.id, PushDeviceTable.lastNotifiedAt)
            .where { (PushDeviceTable.memberId eq memberId) and PushDeviceTable.disabledAt.isNull() }
            .map { it[PushDeviceTable.id] to it[PushDeviceTable.lastNotifiedAt] }
            .forEach { (deviceId, lastNotified) ->
                enqueueInTx(
                    deviceId = deviceId,
                    lastNotifiedAt = lastNotified,
                    now = now,
                    bit = category.pushBit,
                    deliverUntil = deliverUntil,
                )
            }
    }

    private fun enqueueInTx(
        deviceId: Uuid,
        lastNotifiedAt: LocalDateTime?,
        now: LocalDateTime,
        bit: Int,
        deliverUntil: LocalDateTime?,
    ) {
        val throttled = lastNotifiedAt?.plusPush(THROTTLE)
        val nextAt = if (throttled != null && throttled > now) throttled else now
        repeat(ENQUEUE_TRIES) {
            val inserted =
                PushOutboxTable
                    .insertIgnore {
                        it[id] = Uuid.random()
                        it[PushOutboxTable.deviceId] = deviceId
                        it[createdAt] = now
                        it[attempts] = 0
                        it[nextAttemptAt] = nextAt
                        it[status] = QUEUED
                        it[categories] = bit.toShort()
                        it[PushOutboxTable.deliverUntil] = deliverUntil
                    }.insertedCount
            if (inserted > 0) return
            // A row exists: merge into it under its lock. SENDING: it must also be re-armed, or this notice would get no notification.
            // row-lock: FOR UPDATE (push_outbox merge of one device's single open row)
            val row =
                PushOutboxTable
                    .selectAll()
                    .where { PushOutboxTable.deviceId eq deviceId }
                    .forUpdate()
                    .singleOrNull()
            if (row != null) {
                val existing = row[PushOutboxTable.deliverUntil]
                val merged = if (existing == null || deliverUntil == null) null else maxOf(existing, deliverUntil)
                PushOutboxTable.update({ PushOutboxTable.id eq row[PushOutboxTable.id] }) {
                    it[categories] = (row[PushOutboxTable.categories].toInt() or bit).toShort()
                    it[PushOutboxTable.deliverUntil] = merged
                    if (row[PushOutboxTable.status] == SENDING) it[rearm] = true
                }
                return
            }
            // The row vanished between the two statements: try the insert again.
        }
    }

    fun deleteAllOutboxInTx(): Int = PushOutboxTable.deleteWhere { PushOutboxTable.attempts greaterEq 0 }

    /** A row stuck in SENDING (crash mid-send) goes back to QUEUED; a second "new message" notification is harmless. */
    fun reapStaleInTx(now: LocalDateTime): Int =
        PushOutboxTable.update({ (PushOutboxTable.status eq SENDING) and (PushOutboxTable.claimedAt less now.minusPush(STALE_CLAIM)) }) {
            it[status] = QUEUED
            it[claimedAt] = null
            it[rearm] = false
            it[attempts] = PushOutboxTable.attempts + 1
        }

    fun expireOutboxInTx(now: LocalDateTime): Int =
        PushOutboxTable.deleteWhere {
            (PushOutboxTable.status eq QUEUED) and
                (
                    (PushOutboxTable.createdAt less now.minusPush(MAX_AGE)) or
                        (PushOutboxTable.attempts greaterEq MAX_ATTEMPTS) or
                        (PushOutboxTable.deliverUntil less now)
                )
        }

    /**
     * Claims up to [limit] due rows (PostgreSQL: `FOR UPDATE SKIP LOCKED`; elsewhere the conditional `UPDATE` alone decides) and drops the
     * ones that must not be sent: device disabled, session dead (the device is removed) or member no longer an organization member.
     */
    fun claimInTx(
        now: LocalDateTime,
        limit: Int,
    ): List<PushJob> {
        val query =
            PushOutboxTable
                .selectAll()
                .where { (PushOutboxTable.status eq QUEUED) and (PushOutboxTable.nextAttemptAt lessEq now) }
                .orderBy(PushOutboxTable.nextAttemptAt to SortOrder.ASC, PushOutboxTable.id to SortOrder.ASC)
                .limit(limit)
        val locked =
            if (currentDialect is PostgreSQLDialect) {
                // row-lock: FOR UPDATE SKIP LOCKED (push_outbox claim; two pollers never block each other nor take the same row)
                query.forUpdate(ForUpdateOption.PostgreSQL.ForUpdate(ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED))
            } else {
                query
            }
        return locked.toList().mapNotNull { row ->
            val outboxId = row[PushOutboxTable.id]
            val claimed =
                PushOutboxTable.update({ (PushOutboxTable.id eq outboxId) and (PushOutboxTable.status eq QUEUED) }) {
                    it[status] = SENDING
                    it[claimedAt] = now
                }
            if (claimed != 1) return@mapNotNull null
            jobOrDropInTx(
                outboxId = outboxId,
                deviceId = row[PushOutboxTable.deviceId],
                attempts = row[PushOutboxTable.attempts],
                categories = row[PushOutboxTable.categories].toInt(),
                deliverUntil = row[PushOutboxTable.deliverUntil],
                now = now,
            )
        }
    }

    private fun jobOrDropInTx(
        outboxId: Uuid,
        deviceId: Uuid,
        attempts: Int,
        categories: Int,
        deliverUntil: LocalDateTime?,
        now: LocalDateTime,
    ): PushJob? {
        val device = PushDeviceTable.selectAll().where { PushDeviceTable.id eq deviceId }.singleOrNull() ?: return dropInTx(outboxId)
        val sessionAlive =
            !SessionTable
                .select(SessionTable.id)
                .where {
                    (SessionTable.id eq device[PushDeviceTable.sessionId]) and
                        SessionTable.revokedAt.isNull() and
                        (SessionTable.expiresAt greater now)
                }.empty()
        if (!sessionAlive) {
            deleteDevicesInTx(listOf(deviceId))
            return null
        }
        val member =
            MemberTable
                .select(MemberTable.status, MemberTable.anonymizedAt)
                .where { MemberTable.id eq device[PushDeviceTable.memberId] }
                .singleOrNull()
        val receivable =
            member != null &&
                member[MemberTable.anonymizedAt] == null &&
                member[MemberTable.status] in MemberStatusSets.ORGANIZATION_MEMBER
        if (!receivable || device[PushDeviceTable.disabledAt] != null) return dropInTx(outboxId)
        if (deliverUntil != null && deliverUntil < now) return dropInTx(outboxId)
        // V1.9.396: the member's own push switches at the moment of delivery.
        val memberId = device[PushDeviceTable.memberId]
        val off = NotificationSettings.pushDisabledCategories(listOf(memberId))[memberId].orEmpty()
        if (categories and off.fold(0) { mask, category -> mask or category.pushBit }.inv() == 0) return dropInTx(outboxId)
        val ttl =
            deliverUntil
                ?.let { ChronoUnit.SECONDS.between(now.toJavaLocalDateTime(), it.toJavaLocalDateTime()) }
                ?.coerceIn(MIN_TTL_SECONDS, DEFAULT_PUSH_TTL_SECONDS.toLong())
                ?.toInt() ?: DEFAULT_PUSH_TTL_SECONDS
        return PushJob(
            outboxId = outboxId,
            deviceId = deviceId,
            channel = device[PushDeviceTable.channel],
            tokenSealed = device[PushDeviceTable.tokenSealed],
            attempts = attempts,
            ttlSeconds = ttl,
        )
    }

    private fun dropInTx(outboxId: Uuid): PushJob? {
        PushOutboxTable.deleteWhere { PushOutboxTable.id eq outboxId }
        return null
    }

    /** Fence: only the claim that is still current may write its result (the reaper raises `attempts`). */
    private fun fence(job: PushJob): Op<Boolean> =
        (PushOutboxTable.id eq job.outboxId) and (PushOutboxTable.status eq SENDING) and (PushOutboxTable.attempts eq job.attempts)

    fun finishSuccessInTx(
        job: PushJob,
        now: LocalDateTime,
    ) {
        val predicate = fence(job)
        var written = PushOutboxTable.deleteWhere { predicate and (PushOutboxTable.rearm eq false) }
        if (written == 0) written = requeueRearmedInTx(predicate = predicate, now = now)
        if (written == 0) return
        PushDeviceTable.update({ PushDeviceTable.id eq job.deviceId }) {
            it[lastNotifiedAt] = now
            it[lastSuccessAt] = now
            it[failureCount] = 0
        }
    }

    fun finishGoneInTx(job: PushJob) {
        deleteDevicesInTx(listOf(job.deviceId))
    }

    fun finishSkippedInTx(job: PushJob) {
        val predicate = fence(job)
        PushOutboxTable.deleteWhere { predicate }
    }

    /**
     * A transient result is never the device's fault (provider outage, DNS, OAuth, 429/5xx, timeout, undecryptable token): it never
     * counts and never disables. The device row is not touched. The fifth attempt drops the notification, unless a message arrived during
     * that send (rearm): then the row is queued afresh, as in [finishPermanentInTx].
     */
    fun finishTransientInTx(
        job: PushJob,
        now: LocalDateTime,
    ): TransientFinish {
        val predicate = fence(job)
        val attempt = job.attempts + 1
        if (attempt >= MAX_ATTEMPTS) {
            var written = requeueRearmedInTx(predicate = predicate, now = now)
            if (written == 0) written = PushOutboxTable.deleteWhere { predicate }
            return if (written > 0) TransientFinish.GIVEN_UP else TransientFinish.FENCED_OUT
        }
        val written =
            PushOutboxTable.update({ predicate }) {
                it[status] = QUEUED
                it[claimedAt] = null
                it[attempts] = attempt
                it[nextAttemptAt] = now.plusPush(RETRY_BACKOFF[(attempt - 1).coerceIn(0, RETRY_BACKOFF.lastIndex)])
                it[rearm] = false
            }
        return if (written > 0) TransientFinish.RETRY_SCHEDULED else TransientFinish.FENCED_OUT
    }

    fun finishPermanentInTx(
        job: PushJob,
        now: LocalDateTime,
    ) {
        val predicate = fence(job)
        // A message that arrived during the send (rearm) still needs its own notification: keep the row queued, as the other finishers do.
        var written = requeueRearmedInTx(predicate = predicate, now = now)
        if (written == 0) written = PushOutboxTable.deleteWhere { predicate }
        if (written > 0) countFailureInTx(deviceId = job.deviceId, now = now)
    }

    /** Queues the claimed row afresh if a message arrived during its send. Returns the number of rows written (0 or 1). */
    private fun requeueRearmedInTx(
        predicate: Op<Boolean>,
        now: LocalDateTime,
    ): Int =
        PushOutboxTable.update({ predicate and (PushOutboxTable.rearm eq true) }) {
            it[status] = QUEUED
            it[claimedAt] = null
            it[createdAt] = now
            it[nextAttemptAt] = now.plusPush(THROTTLE)
            it[attempts] = 0
            it[rearm] = false
        }

    /**
     * Five permanent results without a success in between disable the device (transient results never count; it stays listed; registering
     * again enables it).
     */
    private fun countFailureInTx(
        deviceId: Uuid,
        now: LocalDateTime,
    ) {
        PushDeviceTable.update({ PushDeviceTable.id eq deviceId }) { it[failureCount] = PushDeviceTable.failureCount + 1 }
        val disabled =
            PushDeviceTable.update({
                (PushDeviceTable.id eq deviceId) and
                    (PushDeviceTable.failureCount greaterEq MAX_FAILURES) and
                    PushDeviceTable.disabledAt.isNull()
            }) { it[disabledAt] = now }
        if (disabled > 0) PushOutboxTable.deleteWhere { PushOutboxTable.deviceId eq deviceId }
    }
}
