package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.NoticeDeliveryTable
import network.lapis.cloud.server.governance.deadline.DecisionKind
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** One notice to be written. [memberId] is `null` only for a guest of an event, who is addressed through [registrationId]. */
internal data class NewNotice(
    val kind: NoticeKind,
    val decisionKind: DecisionKind?,
    val refId: Uuid,
    val refSlot: String,
    val memberId: Uuid?,
    val registrationId: Uuid? = null,
) {
    val recipientKey: String get() = if (memberId != null) "m:$memberId" else "r:$registrationId"
}

internal data class ClaimedNotice(
    val id: Uuid,
    val kind: NoticeKind,
    val decisionKind: DecisionKind?,
    val refId: Uuid,
    val refSlot: String,
    val memberId: Uuid?,
    val registrationId: Uuid?,
    val attempt: Int,
)

/**
 * V1.9.396 -- the ONLY writer of `notice_delivery` (a tripwire test enforces it). Every function runs inside the caller's `transaction {}`.
 * No address and no text is ever stored.
 */
internal object NoticeDeliveryStore {
    private const val CHUNK = 500

    /** Writes the missing notices of one reference; existing ones (same kind, reference, slot and recipient) stay untouched. */
    fun insertIfAbsentInTx(
        notices: List<NewNotice>,
        now: LocalDateTime,
    ): Int {
        var written = 0
        notices.groupBy { Triple(it.kind, it.refId, it.refSlot) }.forEach { (key, group) ->
            val (kind, refId, slot) = key
            val existing =
                NoticeDeliveryTable
                    .select(NoticeDeliveryTable.recipientKey)
                    .where {
                        (NoticeDeliveryTable.kind eq kind.name) and
                            (NoticeDeliveryTable.refId eq refId) and
                            (NoticeDeliveryTable.refSlot eq slot)
                    }.map { it[NoticeDeliveryTable.recipientKey] }
                    .toHashSet()
            group.filter { it.recipientKey !in existing }.distinctBy { it.recipientKey }.chunked(CHUNK).forEach { chunk ->
                NoticeDeliveryTable.batchInsert(data = chunk, ignore = true, shouldReturnGeneratedValues = false) { notice ->
                    this[NoticeDeliveryTable.id] = Uuid.random()
                    this[NoticeDeliveryTable.kind] = notice.kind.name
                    this[NoticeDeliveryTable.decisionKind] = notice.decisionKind?.name
                    this[NoticeDeliveryTable.refId] = notice.refId
                    this[NoticeDeliveryTable.refSlot] = notice.refSlot
                    this[NoticeDeliveryTable.memberId] = notice.memberId
                    this[NoticeDeliveryTable.eventRegistrationId] = notice.registrationId
                    this[NoticeDeliveryTable.recipientKey] = notice.recipientKey
                    this[NoticeDeliveryTable.status] = NoticeStatus.PENDING.name
                    this[NoticeDeliveryTable.attemptCount] = 0
                    this[NoticeDeliveryTable.createdAt] = now
                }
                written += chunk.size
            }
        }
        return written
    }

    /** Claims up to [limit] due rows. PostgreSQL: `FOR UPDATE SKIP LOCKED`; elsewhere the conditional `UPDATE` alone decides. */
    fun claimInTx(
        now: LocalDateTime,
        limit: Int,
    ): List<ClaimedNotice> {
        val query =
            NoticeDeliveryTable
                .selectAll()
                .where {
                    (NoticeDeliveryTable.status eq NoticeStatus.PENDING.name) and
                        NoticeDeliveryTable.claimedAt.isNull() and
                        (NoticeDeliveryTable.nextAttemptAt.isNull() or (NoticeDeliveryTable.nextAttemptAt lessEq now))
                }.orderBy(NoticeDeliveryTable.createdAt to SortOrder.ASC, NoticeDeliveryTable.id to SortOrder.ASC)
                .limit(limit)
        val locked =
            if (currentDialect is PostgreSQLDialect) {
                // row-lock: FOR UPDATE SKIP LOCKED (notice_delivery claim; two workers never block each other nor take the same row)
                query.forUpdate(ForUpdateOption.PostgreSQL.ForUpdate(ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED))
            } else {
                query
            }
        return locked.toList().mapNotNull { row ->
            val id = row[NoticeDeliveryTable.id]
            val attempt = row[NoticeDeliveryTable.attemptCount] + 1
            val won =
                NoticeDeliveryTable.update({
                    (NoticeDeliveryTable.id eq id) and
                        (NoticeDeliveryTable.status eq NoticeStatus.PENDING.name) and
                        NoticeDeliveryTable.claimedAt.isNull()
                }) {
                    it[claimedAt] = now
                    it[attemptCount] = attempt
                }
            if (won != 1) return@mapNotNull null
            ClaimedNotice(
                id = id,
                kind = NoticeKind.valueOf(row[NoticeDeliveryTable.kind]),
                decisionKind = row[NoticeDeliveryTable.decisionKind]?.let { DecisionKind.valueOf(it) },
                refId = row[NoticeDeliveryTable.refId],
                refSlot = row[NoticeDeliveryTable.refSlot],
                memberId = row[NoticeDeliveryTable.memberId],
                registrationId = row[NoticeDeliveryTable.eventRegistrationId],
                attempt = attempt,
            )
        }
    }

    fun finishInTx(
        id: Uuid,
        status: NoticeStatus,
        now: LocalDateTime,
        errorClass: String? = null,
    ) {
        NoticeDeliveryTable.update({ (NoticeDeliveryTable.id eq id) and (NoticeDeliveryTable.status eq NoticeStatus.PENDING.name) }) {
            it[NoticeDeliveryTable.status] = status.name
            it[claimedAt] = null
            it[nextAttemptAt] = null
            it[finishedAt] = now
            it[NoticeDeliveryTable.errorClass] = errorClass
        }
    }

    fun retryInTx(
        id: Uuid,
        nextAttemptAt: LocalDateTime,
    ) {
        NoticeDeliveryTable.update({ (NoticeDeliveryTable.id eq id) and (NoticeDeliveryTable.status eq NoticeStatus.PENDING.name) }) {
            it[claimedAt] = null
            it[NoticeDeliveryTable.nextAttemptAt] = nextAttemptAt
        }
    }

    /** The instance switch of [kinds] is off: open, unclaimed rows end without being sent. */
    fun cancelOpenInTx(
        kinds: List<NoticeKind>,
        now: LocalDateTime,
    ): Int =
        NoticeDeliveryTable.update({
            (NoticeDeliveryTable.status eq NoticeStatus.PENDING.name) and
                NoticeDeliveryTable.claimedAt.isNull() and
                (NoticeDeliveryTable.kind inList kinds.map { it.name })
        }) {
            it[status] = NoticeStatus.CANCELLED.name
            it[nextAttemptAt] = null
            it[finishedAt] = now
        }

    /** A claim whose outcome never came back: the mail may or may not have gone out, so it is never sent again. */
    fun recoverAbandonedInTx(
        claimedBefore: LocalDateTime,
        now: LocalDateTime,
    ): Int =
        NoticeDeliveryTable.update({
            (NoticeDeliveryTable.status eq NoticeStatus.PENDING.name) and
                NoticeDeliveryTable.claimedAt.isNotNull() and
                (NoticeDeliveryTable.claimedAt less claimedBefore)
        }) {
            it[status] = NoticeStatus.INTERRUPTED.name
            it[claimedAt] = null
            it[nextAttemptAt] = null
            it[finishedAt] = now
        }

    fun purgeFinishedInTx(cutoff: LocalDateTime): Int =
        NoticeDeliveryTable.deleteWhere {
            (NoticeDeliveryTable.status neq NoticeStatus.PENDING.name) and (NoticeDeliveryTable.createdAt less cutoff)
        }

    fun deleteForMemberInTx(memberId: Uuid): Int = NoticeDeliveryTable.deleteWhere { NoticeDeliveryTable.memberId eq memberId }
}
