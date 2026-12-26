package network.lapis.cloud.server.rpc

import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.VoteBallotTable
import network.lapis.cloud.server.db.generated.VoteOptionTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.governance.deadline.DecisionCloseActor
import network.lapis.cloud.server.governance.deadline.DecisionDeadline
import network.lapis.cloud.server.governance.deadline.DecisionKind
import network.lapis.cloud.server.governance.deadline.auditAutoClosed
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.server.tender.tenderConflictedMemberIdsForMotion
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.MotionStatus
import network.lapis.cloud.shared.domain.ResolutionInput
import network.lapis.cloud.shared.domain.ResolutionMode
import network.lapis.cloud.shared.domain.ResolutionStatus
import network.lapis.cloud.shared.domain.VoteStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.uuid.Uuid

private val ZERO_LTR: BigDecimal = BigDecimal.ZERO.setScale(2)

/**
 * Runs the Vickrey settlement ([computeVickreySettlement]) and writes it into the resolution book (V1.9.396: the body of
 * `GovernanceService.closeVote`, shared with the deadline poller, so there is exactly ONE settlement path for the LTR stakes). Must run inside
 * a transaction. Lock order: motion(s) ascending, then the vote FOR UPDATE, audit last.
 *
 * Returns `false` without writing when [actor] is the deadline and the vote is no longer open or its deadline has moved.
 */
internal fun closeVoteLocked(
    policy: VotingRightPolicy,
    voteId: Uuid,
    actor: DecisionCloseActor,
): Boolean {
    val abId = voteId
    // motion_id never changes, so it can be read before any lock.
    val motionId =
        VoteTable
            .selectAll()
            .where { VoteTable.id eq abId }
            .singleOrNull()
            ?.get(VoteTable.motionId)
            ?: throw NotFoundException("Vote $abId not found")
    // forUpdate(): same lock discipline as resolveMotion's own Motion-row read -- see its
    // KDoc for the submitMotion race this closes; closeVote is the second path capable of
    // finalizing a main motion, so it needs the identical lock.
    // V1.9.54: adopting an amendment writes the target's `currentText`, so the target is locked as well,
    // in the same ascending-id order as resolveMotion (amends_motion_id never changes, so the peek needs
    // no lock) -- otherwise closeVote (A -> T) and resolveMotion (T -> A) could deadlock on one amendment.
    val amendsPeek =
        MotionTable
            .select(MotionTable.amendsMotionId)
            .where { MotionTable.id eq motionId }
            .singleOrNull()
            ?.get(MotionTable.amendsMotionId)
    var motionRowLocked: ResultRow? = null
    if (amendsPeek != null) {
        listOf(motionId, amendsPeek).sortedBy { it.toString() }.forEach { lockedId ->
            val locked = MotionDecisionLock.lockMotion(lockedId)
            if (lockedId == motionId) motionRowLocked = locked
        }
    } else {
        motionRowLocked = MotionDecisionLock.lockMotion(motionId)
    }
    val motionRow = checkNotNull(motionRowLocked)
    // V1.9.23: the vote row is re-read FOR UPDATE only AFTER the motion lock. Before, it was read
    // before the lock and its stale status was "re-checked" below, so two concurrent closeVote calls
    // could both settle and both write a resolution.
    val voteRow =
        VoteTable
            .selectAll()
            .where { VoteTable.id eq abId }
            .forUpdate()
            .single()
    val committeeId = motionRow[MotionTable.targetCommitteeId]
    val current = (actor as? DecisionCloseActor.Member)?.current
    if (current != null && !current.canRecordForMeeting(committeeId)) throw ForbiddenException()
    if (voteRow[VoteTable.status] != VoteStatus.OPEN) {
        if (current == null) return false
        throw ConflictException("Vote $abId is ${voteRow[VoteTable.status]}, expected OPEN")
    }
    // Re-checked under the lock: an extension may have moved the deadline since the poller read it.
    if (current == null &&
        !DecisionDeadline.isPastDeadline(closesAt = voteRow[VoteTable.closesAt], wallNow = OrganizationTimeZone.wallNow())
    ) {
        return false
    }
    // V1.9.23: an election on the same motion owns the decision; the motion must still be undecided.
    MotionDecisionLock.requireNoActiveElection(motionId)
    MotionDecisionLock.requireUndecided(motionRow)
    // Änderungsantrag (V0.2.6) ordering guard: same invariant resolveMotion enforces --
    // required for soundness here too, since closeVote is a second path capable of
    // finalizing a main motion that still has pending amendments.
    if (motionRow[MotionTable.amendsMotionId] == null) requireNoPendingAmendments(motionRow[MotionTable.id])

    val optionRows = VoteOptionTable.selectAll().where { VoteOptionTable.voteId eq abId }.toList()
    val optionIds = optionRows.map { it[VoteOptionTable.id] }
    val labelByOptionId = optionRows.associate { it[VoteOptionTable.id] to it[VoteOptionTable.label] }
    val ballotRows = VoteBallotTable.selectAll().where { VoteBallotTable.voteId eq abId }.toList()
    val ballots =
        ballotRows.map {
            Ballot(
                memberId = it[VoteBallotTable.memberId],
                optionId = it[VoteBallotTable.optionId],
                stake = it[VoteBallotTable.stakeLtr],
            )
        }
    val settlement = computeVickreySettlement(ballots = ballots, optionIds = optionIds)
    val now = DbClock.nowLocalDateTime()

    ballotRows.forEach { row ->
        val ballotId = row[VoteBallotTable.id]
        val memberId = row[VoteBallotTable.memberId]
        val settled = settlement.charges[memberId] ?: ZERO_LTR
        VoteBallotTable.update({ VoteBallotTable.id eq ballotId }) {
            it[settledLtr] = settled
        }
    }

    val resolutionStatus =
        when (val winnerId = settlement.winnerOptionId) {
            null -> ResolutionStatus.POSTPONED
            else -> {
                val winnerLabel = labelByOptionId.getValue(winnerId)
                if (winnerLabel.equals("NO", ignoreCase = true)) ResolutionStatus.REJECTED else ResolutionStatus.ADOPTED
            }
        }
    // V1.9.54: an adopted amendment rewrites the target's text, so the target must not be in the middle
    // of its own decision path (e.g. an ADVISORY consensus running on it) -- same guard as resolveMotion.
    if (resolutionStatus == ResolutionStatus.ADOPTED && amendsPeek != null) {
        MotionDecisionLock.requireNoRunningDecisionPath(amendsPeek)
    }
    val (votesYes, votesNo) =
        if (optionRows.size == 2) {
            val yes = ballotRows.count { labelByOptionId[it[VoteBallotTable.optionId]].equals("YES", ignoreCase = true) }
            val no = ballotRows.count { labelByOptionId[it[VoteBallotTable.optionId]].equals("NO", ignoreCase = true) }
            yes to no
        } else {
            0 to 0
        }

    val sId = voteRow[VoteTable.meetingId]
    val scheduledDate =
        MeetingTable
            .selectAll()
            .where { MeetingTable.id eq sId }
            .single()[MeetingTable.scheduledAt]
            .date
    // Änderungsantrag (V0.2.6): current working text, not the immutable original -- same
    // as resolveMotion, see MotionDto.effectiveText KDoc.
    val effectiveText = motionRow[MotionTable.currentText] ?: motionRow[MotionTable.text]
    val resolutionInput =
        ResolutionInput(
            agendaItemId = motionRow[MotionTable.agendaItemId]?.toString(),
            title = motionRow[MotionTable.title],
            text = effectiveText,
            votesYes = votesYes,
            votesNo = votesNo,
            votesAbstain = 0,
            status = resolutionStatus,
        )
    val resolution =
        insertResolutionRow(
            policy = policy,
            sId = sId,
            committeeId = committeeId,
            scheduledDate = scheduledDate,
            input = resolutionInput,
            // Automatic close: the resolution is recorded in the name of whoever opened the vote.
            recordedById = current?.memberId ?: voteRow[VoteTable.openedBy],
            resolutionMode = ResolutionMode.MERITOCRATIC,
            voteId = abId,
            // V1.9.201: the bidders of a tender never count on its award motion.
            excludedMemberIds = tenderConflictedMemberIdsForMotion(motionRow[MotionTable.id]),
        )

    val newMotionStatus =
        when (resolutionStatus) {
            ResolutionStatus.ADOPTED -> MotionStatus.RESOLVED
            ResolutionStatus.REJECTED -> MotionStatus.REJECTED
            ResolutionStatus.POSTPONED -> MotionStatus.POSTPONED
        }
    MotionTable.update({ MotionTable.id eq motionRow[MotionTable.id] }) {
        it[MotionTable.status] = newMotionStatus
        it[MotionTable.resolutionId] = Uuid.parse(resolution.id)
        // V1.9.376: a postponed motion is rescheduled afresh -- the urgent reason of the earlier scheduling does not carry over.
        if (newMotionStatus == MotionStatus.POSTPONED) it[MotionTable.scheduledUrgentReason] = null
    }

    VoteTable.update({ VoteTable.id eq abId }) {
        it[status] = VoteStatus.CLOSED
        it[closedAt] = now
        it[winnerOptionId] = settlement.winnerOptionId
        it[secondPriceLtr] = settlement.secondPrice
        it[resolutionId] = Uuid.parse(resolution.id)
    }
    // Änderungsantrag (V0.2.6) adoption via the Vickrey path -- same mechanic as
    // resolveMotion, must run BEFORE auditResolutionCreate below (deadlock-avoidance
    // "last write" contract).
    val amendsId = motionRow[MotionTable.amendsMotionId]
    if (amendsId != null && resolutionStatus == ResolutionStatus.ADOPTED) {
        MotionTable.update({ MotionTable.id eq amendsId }) {
            it[MotionTable.currentText] = motionRow[MotionTable.text]
        }
    }
    // V0.5.3 GoBD audit log: called last, after VoteTable.update, so this satisfies
    // AuditLogRecorder's deadlock-avoidance contract -- see auditResolutionCreate KDoc.
    auditResolutionCreate(resolution = resolution, current = current)
    if (current == null) auditAutoClosed(kind = DecisionKind.VOTE, refId = abId, closesAt = voteRow[VoteTable.closesAt])
    return true
}
