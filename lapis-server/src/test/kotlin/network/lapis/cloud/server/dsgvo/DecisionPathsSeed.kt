package network.lapis.cloud.server.dsgvo

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.ElectionBallotTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.db.generated.WrittenResolutionBallotTable
import network.lapis.cloud.server.db.generated.WrittenResolutionEligibleVoterTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.ElectionType
import network.lapis.cloud.shared.domain.MotionStatus
import network.lapis.cloud.shared.domain.ProxyAdmissionDecision
import network.lapis.cloud.shared.domain.ResolutionMode
import network.lapis.cloud.shared.domain.ResolutionStatus
import network.lapis.cloud.shared.domain.VotingProxyChannel
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** V1.9.405 -- direct rows of the V207/V208 tables for the DSGVO tests (the CHECK constraints of the migrations hold). */
internal val SEED_AT = LocalDateTime(2026, 1, 1, 0, 0)

/** Must run inside a transaction. A paper proxy when [recordedBy] is set, a portal proxy otherwise. */
internal fun seedProxy(
    meetingId: Uuid,
    grantor: Uuid,
    holder: Uuid,
    status: VotingProxyStatus = VotingProxyStatus.ACTIVE,
    recordedBy: Uuid? = null,
    changedBy: Uuid? = null,
    reason: VotingProxyStatusReason? = null,
): Uuid {
    val id = Uuid.random()
    val open = status == VotingProxyStatus.ACTIVE || status == VotingProxyStatus.WAITING
    VotingProxyTable.insert {
        it[VotingProxyTable.id] = id
        it[VotingProxyTable.meetingId] = meetingId
        it[grantorMemberId] = grantor
        it[holderMemberId] = holder
        it[VotingProxyTable.status] = status
        it[statusReason] = reason
        it[channel] = if (recordedBy == null) VotingProxyChannel.PORTAL else VotingProxyChannel.PAPER
        it[declaredAt] = SEED_AT
        it[paperPresentedAt] = if (recordedBy == null) null else SEED_AT
        it[VotingProxyTable.recordedBy] = recordedBy
        it[statusChangedAt] = SEED_AT
        it[statusChangedBy] = changedBy
        it[openGrantorKey] = if (open) grantor else null
    }
    return id
}

/** Must run inside a transaction. An ADOPTED written resolution also gets its resolution row. */
internal fun seedWrittenResolution(
    committeeId: Uuid,
    startedBy: Uuid,
    eligible: List<Uuid> = emptyList(),
    ballots: Map<Uuid, ElectionAnswer> = emptyMap(),
    status: WrittenResolutionStatus = WrittenResolutionStatus.OPEN,
    title: String = "Umlauf Titel",
    closesAt: LocalDateTime = LocalDateTime(2030, 1, 1, 0, 0),
    reason: WrittenResolutionNotReachedReason? = null,
): Uuid {
    val id = Uuid.random()
    val open = status == WrittenResolutionStatus.OPEN
    WrittenResolutionTable.insert {
        it[WrittenResolutionTable.id] = id
        it[WrittenResolutionTable.committeeId] = committeeId
        it[WrittenResolutionTable.title] = title
        it[text] = "Umlauf Text"
        it[rule] = WrittenResolutionRule.UNANIMOUS_CONSENT
        it[WrittenResolutionTable.status] = WrittenResolutionStatus.OPEN
        it[WrittenResolutionTable.startedBy] = startedBy
        it[startedAt] = SEED_AT
        it[WrittenResolutionTable.closesAt] = closesAt
        it[electorateFrozenAt] = SEED_AT
        it[electorateCount] = eligible.size
    }
    eligible.forEach { member ->
        WrittenResolutionEligibleVoterTable.insert {
            it[WrittenResolutionEligibleVoterTable.id] = Uuid.random()
            it[writtenResolutionId] = id
            it[memberId] = member
        }
    }
    ballots.forEach { (member, answer) ->
        WrittenResolutionBallotTable.insert {
            it[WrittenResolutionBallotTable.id] = Uuid.random()
            it[writtenResolutionId] = id
            it[memberId] = member
            it[WrittenResolutionBallotTable.answer] = answer
            it[castAt] = SEED_AT
        }
    }
    if (open) return id
    if (status == WrittenResolutionStatus.NOT_REACHED) {
        WrittenResolutionTable.update({ WrittenResolutionTable.id eq id }) {
            it[WrittenResolutionTable.status] = status
            it[notReachedReason] = reason
            it[decidedAt] = SEED_AT
        }
        return id
    }
    val resolution = Uuid.random()
    ResolutionTable.insert {
        it[ResolutionTable.id] = resolution
        it[number] = "UML-${id.toString().take(8)}"
        it[ResolutionTable.title] = title
        it[ResolutionTable.text] = "Umlauf Text"
        it[votesYes] = ballots.values.count { a -> a == ElectionAnswer.YES }
        it[votesNo] = ballots.values.count { a -> a == ElectionAnswer.NO }
        it[votesAbstain] = ballots.values.count { a -> a == ElectionAnswer.ABSTAIN }
        it[quorumMet] = true
        it[ResolutionTable.status] =
            if (status == WrittenResolutionStatus.ADOPTED) ResolutionStatus.ADOPTED else ResolutionStatus.REJECTED
        it[decidedAt] = SEED_AT
        it[recordedBy] = startedBy
        it[resolutionMode] = ResolutionMode.WRITTEN_RESOLUTION
        it[meetingId] = null
        it[writtenResolutionId] = id
    }
    WrittenResolutionTable.update({ WrittenResolutionTable.id eq id }) {
        it[WrittenResolutionTable.status] = status
        it[decidedAt] = SEED_AT
        it[resolutionId] = resolution
        it[votesYes] = ballots.values.count { a -> a == ElectionAnswer.YES }
        it[votesNo] = ballots.values.count { a -> a == ElectionAnswer.NO }
        it[votesAbstain] = ballots.values.count { a -> a == ElectionAnswer.ABSTAIN }
        it[votesMissing] = eligible.size - ballots.size
    }
    return id
}

/** Must run inside a transaction: a NOT_ADMITTED decision without a resolution, taken by [decidedBy]. */
internal fun seedAdmissionDecision(
    meetingId: Uuid,
    decidedBy: Uuid,
) {
    MeetingTable.update({ MeetingTable.id eq meetingId }) {
        it[proxyAdmissionDecision] = ProxyAdmissionDecision.NOT_ADMITTED
        it[proxyAdmissionWithoutResolution] = true
        it[proxyAdmissionDecidedAt] = SEED_AT
        it[proxyAdmissionDecidedBy] = decidedBy
    }
}

/** Must run inside a transaction: an open, named YES_NO election with its motion; returns motion id to election id. */
internal fun seedOpenElection(
    committeeId: Uuid,
    meetingId: Uuid,
    submitter: Uuid,
): Pair<Uuid, Uuid> {
    val motion = Uuid.random()
    val election = Uuid.random()
    MotionTable.insert {
        it[id] = motion
        it[targetCommitteeId] = committeeId
        it[title] = "Antrag"
        it[rationale] = "R"
        it[text] = "T"
        it[submitterMemberId] = submitter
        it[status] = MotionStatus.SCHEDULED
        it[submittedAt] = SEED_AT
        it[MotionTable.meetingId] = meetingId
    }
    ElectionTable.insert {
        it[id] = election
        it[motionId] = motion
        it[ElectionTable.meetingId] = meetingId
        it[title] = "Wahl"
        it[electionType] = ElectionType.YES_NO
        it[secret] = false
        it[seatCount] = 1
        it[activeMotionId] = motion
        it[tallyThreshold] = 2
        it[requiredMajorityPercent] = 50
        it[status] = ElectionStatus.OPEN
        it[openedBy] = submitter
        it[openedAt] = SEED_AT
        it[resolutionId] = null
    }
    return motion to election
}

/** Must run inside a transaction: an open ballot of [voter] which [castBy] cast for them. */
internal fun seedCarriedBallot(
    electionId: Uuid,
    voter: Uuid,
    castBy: Uuid,
) {
    ElectionBallotTable.insert {
        it[id] = Uuid.random()
        it[ElectionBallotTable.electionId] = electionId
        it[memberId] = voter
        it[castByMemberId] = castBy
        it[receiptCode] = "RCPT-${Uuid.random().toString().take(8)}"
        it[castAt] = SEED_AT
    }
}
