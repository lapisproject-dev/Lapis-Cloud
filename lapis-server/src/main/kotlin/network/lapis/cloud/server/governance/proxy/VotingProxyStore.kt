package network.lapis.cloud.server.governance.proxy

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.shared.domain.VotingProxyChannel
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.402 -- the ONLY writer of [VotingProxyTable] (`VotingProxyWriterTripwireTest`). It keeps `open_grantor_key` in step with the status:
 * set exactly while WAITING or ACTIVE, which is what the unique index on (meeting, open_grantor_key) relies on.
 */
internal object VotingProxyStore {
    val OPEN_STATUSES: List<VotingProxyStatus> = listOf(VotingProxyStatus.WAITING, VotingProxyStatus.ACTIVE)

    fun insert(
        meetingId: Uuid,
        grantorId: Uuid,
        holderId: Uuid,
        status: VotingProxyStatus,
        channel: VotingProxyChannel,
        paperPresentedAt: LocalDateTime?,
        recordedBy: Uuid?,
        now: LocalDateTime,
    ): Uuid {
        require(status in OPEN_STATUSES)
        val id = Uuid.random()
        VotingProxyTable.insert {
            it[VotingProxyTable.id] = id
            it[VotingProxyTable.meetingId] = meetingId
            it[grantorMemberId] = grantorId
            it[holderMemberId] = holderId
            it[VotingProxyTable.status] = status
            it[statusReason] = null
            it[VotingProxyTable.channel] = channel
            it[declaredAt] = now
            it[VotingProxyTable.paperPresentedAt] = paperPresentedAt
            it[VotingProxyTable.recordedBy] = recordedBy
            it[statusChangedAt] = now
            it[statusChangedBy] = recordedBy ?: grantorId
            it[openGrantorKey] = grantorId
        }
        return id
    }

    /** Moves one proxy to [status]. */
    fun transition(
        row: ResultRow,
        status: VotingProxyStatus,
        reason: VotingProxyStatusReason?,
        by: Uuid?,
        now: LocalDateTime,
    ) {
        val id = row[VotingProxyTable.id]
        val open = status in OPEN_STATUSES
        VotingProxyTable.update({ VotingProxyTable.id eq id }) {
            it[VotingProxyTable.status] = status
            it[statusReason] = reason
            it[statusChangedAt] = now
            it[statusChangedBy] = by
            it[openGrantorKey] = if (open) row[grantorMemberId] else null
        }
    }

    fun byId(
        id: Uuid,
        lock: Boolean = false,
    ): ResultRow? {
        val query = VotingProxyTable.selectAll().where { VotingProxyTable.id eq id }
        return (if (lock) query.forUpdate() else query).singleOrNull()
    }

    fun ofMeeting(meetingId: Uuid): List<ResultRow> =
        VotingProxyTable
            .selectAll()
            .where { VotingProxyTable.meetingId eq meetingId }
            .toList()
            .sortedWith(compareBy({ it[VotingProxyTable.declaredAt] }, { it[VotingProxyTable.id].toString() }))

    /** The WAITING and ACTIVE proxies of a meeting, locked `FOR UPDATE`. */
    fun openOfMeetingForUpdate(meetingId: Uuid): List<ResultRow> =
        VotingProxyTable
            .selectAll()
            .where { (VotingProxyTable.meetingId eq meetingId) and (VotingProxyTable.status inList OPEN_STATUSES) }
            .forUpdate()
            .toList()

    /** The open proxy of one grantor, locked `FOR UPDATE`. */
    fun openOfGrantor(
        meetingId: Uuid,
        grantorId: Uuid,
        lock: Boolean,
    ): ResultRow? {
        val query =
            VotingProxyTable
                .selectAll()
                .where { (VotingProxyTable.meetingId eq meetingId) and (VotingProxyTable.openGrantorKey eq grantorId) }
        return (if (lock) query.forUpdate() else query).singleOrNull()
    }

    fun hasOpenProxy(
        meetingId: Uuid,
        grantorId: Uuid,
    ): Boolean = openOfGrantor(meetingId = meetingId, grantorId = grantorId, lock = false) != null
}
