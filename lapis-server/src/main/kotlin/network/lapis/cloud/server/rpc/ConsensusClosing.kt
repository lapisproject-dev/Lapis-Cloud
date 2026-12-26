package network.lapis.cloud.server.rpc

import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.governance.deadline.DecisionCloseActor
import network.lapis.cloud.server.governance.deadline.DecisionDeadline
import network.lapis.cloud.server.governance.deadline.DecisionKind
import network.lapis.cloud.server.governance.deadline.auditAutoClosed
import network.lapis.cloud.server.security.canManageSystemicConsensus
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.SystemicConsensusStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.396 -- the body of `SystemicConsensusService.closeRating`, shared with the deadline poller. Must run inside a transaction. `null`
 * (nothing written) only for the deadline actor, when the round is no longer open or its deadline has moved.
 */
internal fun closeRatingLocked(
    systemicConsensusId: Uuid,
    actor: DecisionCloseActor,
): ClosedBallot? {
    val row =
        SystemicConsensusTable
            .selectAll()
            .where { SystemicConsensusTable.id eq systemicConsensusId }
            .forUpdate()
            .singleOrNull() ?: throw NotFoundException("SystemicConsensus $systemicConsensusId not found")
    val current = (actor as? DecisionCloseActor.Member)?.current
    if (current != null) {
        val committeeId =
            MotionTable
                .select(MotionTable.targetCommitteeId)
                .where { MotionTable.id eq row[SystemicConsensusTable.motionId] }
                .single()[MotionTable.targetCommitteeId]
        if (!current.canManageSystemicConsensus(committeeId)) throw ForbiddenException()
    }
    val status = row[SystemicConsensusTable.status]
    if (status != SystemicConsensusStatus.RATING) {
        if (current == null) return null
        throw ConflictException("SystemicConsensus $systemicConsensusId is $status, expected RATING")
    }
    val closesAt = row[SystemicConsensusTable.closesAt]
    if (current == null && !DecisionDeadline.isPastDeadline(closesAt = closesAt, wallNow = OrganizationTimeZone.wallNow())) return null
    SystemicConsensusTable.update({ SystemicConsensusTable.id eq systemicConsensusId }) {
        it[SystemicConsensusTable.status] = SystemicConsensusStatus.CLOSED
        it[ratingClosedAt] = DbClock.nowLocalDateTime()
    }
    if (current == null) auditAutoClosed(kind = DecisionKind.CONSENSUS, refId = systemicConsensusId, closesAt = closesAt)
    return ClosedBallot(secret = row[SystemicConsensusTable.secret], meetingId = row[SystemicConsensusTable.meetingId])
}
