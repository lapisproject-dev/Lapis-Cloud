package network.lapis.cloud.server.rpc

import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.governance.deadline.DecisionCloseActor
import network.lapis.cloud.server.governance.deadline.DecisionDeadline
import network.lapis.cloud.server.governance.deadline.DecisionKind
import network.lapis.cloud.server.governance.deadline.auditAutoClosed
import network.lapis.cloud.server.security.isElectionBoard
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.396 -- the body of `ElectionService.closeVoting`, shared with the deadline poller. Must run inside a transaction. `null` (nothing
 * written) only for the deadline actor, when the election is no longer open or its deadline has moved.
 */
internal fun closeVotingLocked(
    electionId: Uuid,
    actor: DecisionCloseActor,
): ClosedBallot? {
    val row = lockElectionRow(electionId)
    val current = (actor as? DecisionCloseActor.Member)?.current
    if (current != null && !current.isElectionBoard(electionId)) throw ForbiddenException()
    val status = row[ElectionTable.status]
    if (status != ElectionStatus.OPEN) {
        if (current == null) return null
        throw ConflictException("Election $electionId is $status, expected OPEN")
    }
    val closesAt = row[ElectionTable.closesAt]
    if (current == null && !DecisionDeadline.isPastDeadline(closesAt = closesAt, wallNow = OrganizationTimeZone.wallNow())) return null
    ElectionTable.update({ ElectionTable.id eq electionId }) {
        it[ElectionTable.status] = ElectionStatus.CLOSED
        it[votingClosedAt] = DbClock.nowLocalDateTime()
    }
    if (current == null) auditAutoClosed(kind = DecisionKind.ELECTION, refId = electionId, closesAt = closesAt)
    return ClosedBallot(secret = row[ElectionTable.secret], meetingId = row[ElectionTable.meetingId])
}
