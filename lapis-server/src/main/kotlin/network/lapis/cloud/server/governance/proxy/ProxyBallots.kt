package network.lapis.cloud.server.governance.proxy

import network.lapis.cloud.server.db.generated.ElectionBallotTable
import network.lapis.cloud.server.db.generated.ElectionEligibleVoterTable
import network.lapis.cloud.server.db.generated.ElectionParticipationTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.ProxyCarryReason
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** V1.9.402 -- the database facts behind the proxy rules of an election ballot. Call under the election row lock. */
internal object ProxyBallots {
    fun factsFor(
        proxyRow: ResultRow,
        electionRow: ResultRow,
        policy: VotingRightPolicy,
    ): CarryFacts {
        val electionId = electionRow[ElectionTable.id]
        val meetingId = electionRow[ElectionTable.meetingId]
        val grantor = proxyRow[VotingProxyTable.grantorMemberId]
        val holder = proxyRow[VotingProxyTable.holderMemberId]
        val present = presentMemberIds(meetingId)
        return CarryFacts(
            status = proxyRow[VotingProxyTable.status],
            grantorPresent = grantor in present,
            grantorVoted = hasVoted(electionId = electionId, memberId = grantor),
            grantorInElectorate =
                inSnapshot(
                    electionId = electionId,
                    memberId = grantor,
                ) &&
                    holdsRight(memberId = grantor, policy = policy),
            holderPresent = holder in present,
            holderHasVotingRight = inSnapshot(electionId = electionId, memberId = holder) && holdsRight(memberId = holder, policy = policy),
            excludedDecision = electionRow[ElectionTable.secret],
        )
    }

    /** The checks of a ballot carried by [holderId] for [grantorId]; throws when it must not be written. */
    fun requireCarriedBallotAllowed(
        electionRow: ResultRow,
        holderId: Uuid,
        grantorId: Uuid,
        policy: VotingRightPolicy,
    ) {
        if (electionRow[ElectionTable.secret]) {
            throw ForbiddenException("Bei geheimen Wahlen gibt es keine Stimmrechtsübertragung.")
        }
        val proxy = VotingProxyStore.openOfGrantor(meetingId = electionRow[ElectionTable.meetingId], grantorId = grantorId, lock = true)
        if (proxy == null || proxy[VotingProxyTable.holderMemberId] != holderId) throw ForbiddenException()
        val verdict = VotingProxyRules.carriedBallotApplies(factsFor(proxyRow = proxy, electionRow = electionRow, policy = policy))
        if (verdict is CarryVerdict.NotApplicable) {
            if (verdict.reason == ProxyCarryReason.GRANTOR_VOTED) {
                throw ConflictException("Für diese Person wurde bei dieser Entscheidung schon abgestimmt.")
            }
            throw ConflictException("Die übertragene Stimme kann gerade nicht abgegeben werden (${verdict.reason}).")
        }
    }

    /** R3: whether [memberId] has transferred the vote of this election to a holder who is present. */
    fun ownBallotBlocked(
        electionRow: ResultRow,
        memberId: Uuid,
        policy: VotingRightPolicy,
    ): Boolean {
        if (electionRow[ElectionTable.secret]) return false
        val proxy =
            VotingProxyStore.openOfGrantor(meetingId = electionRow[ElectionTable.meetingId], grantorId = memberId, lock = true)
                ?: return false
        if (proxy[VotingProxyTable.status] != VotingProxyStatus.ACTIVE) return false
        return VotingProxyRules.ownBallotBlockedByProxy(factsFor(proxyRow = proxy, electionRow = electionRow, policy = policy))
    }

    /** How many ballots of the election were cast by a holder. A count only, never who voted what. */
    fun carriedBallotCount(electionId: Uuid): Int =
        ElectionBallotTable
            .selectAll()
            .where { (ElectionBallotTable.electionId eq electionId) and ElectionBallotTable.castByMemberId.isNotNull() }
            .count()
            .toInt()

    fun hasVoted(
        electionId: Uuid,
        memberId: Uuid,
    ): Boolean =
        ElectionBallotTable
            .selectAll()
            .where { (ElectionBallotTable.electionId eq electionId) and (ElectionBallotTable.memberId eq memberId) }
            .count() > 0 ||
            ElectionParticipationTable
                .selectAll()
                .where { (ElectionParticipationTable.electionId eq electionId) and (ElectionParticipationTable.memberId eq memberId) }
                .count() > 0

    fun inSnapshot(
        electionId: Uuid,
        memberId: Uuid,
    ): Boolean =
        ElectionEligibleVoterTable
            .selectAll()
            .where { (ElectionEligibleVoterTable.electionId eq electionId) and (ElectionEligibleVoterTable.memberId eq memberId) }
            .count() > 0

    /** The live floor of a ballot: organization member with voting right. */
    private fun holdsRight(
        memberId: Uuid,
        policy: VotingRightPolicy,
    ): Boolean {
        val row = MemberTable.selectAll().where { MemberTable.id eq memberId }.singleOrNull() ?: return false
        return row[MemberTable.status] in MemberStatusSets.ORGANIZATION_MEMBER && policy.holds(row)
    }
}
