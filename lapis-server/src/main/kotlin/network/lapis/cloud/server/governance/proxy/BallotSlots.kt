package network.lapis.cloud.server.governance.proxy

import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.BallotSlotDto
import network.lapis.cloud.shared.domain.BallotSlotState
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.ProtocolProxyDto
import network.lapis.cloud.shared.domain.ProxyCarryReason
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.402 -- the caller's own vote plus the votes they carry in an open election (empty for a closed one or a caller outside the
 * electorate). A secret election has the own slot only. Read only; must run inside a transaction. The server decides again on every cast.
 */
internal fun ballotSlots(
    current: CurrentMember,
    electionId: Uuid,
    policy: VotingRightPolicy,
): List<BallotSlotDto> {
    val election =
        ElectionTable.selectAll().where { ElectionTable.id eq electionId }.singleOrNull()
            ?: throw NotFoundException("Election $electionId not found")
    if (election[ElectionTable.status] != ElectionStatus.OPEN) return emptyList()
    if (!ProxyBallots.inSnapshot(electionId = electionId, memberId = current.memberId)) return emptyList()
    val meetingId = election[ElectionTable.meetingId]
    val secret = election[ElectionTable.secret]

    fun name(memberId: Uuid) = MemberTable.selectAll().where { MemberTable.id eq memberId }.single()[MemberTable.displayName]

    val ownProxy = VotingProxyStore.openOfGrantor(meetingId = meetingId, grantorId = current.memberId, lock = false)
    val ownBlocked =
        !secret &&
            ownProxy != null &&
            VotingProxyRules.ownBallotBlockedByProxy(ProxyBallots.factsFor(proxyRow = ownProxy, electionRow = election, policy = policy))
    val ownState =
        when {
            ProxyBallots.hasVoted(electionId = electionId, memberId = current.memberId) -> BallotSlotState.CAST
            ownBlocked -> BallotSlotState.NOT_APPLICABLE
            else -> BallotSlotState.OPEN
        }
    val own =
        BallotSlotDto(
            memberId = current.memberId.toString(),
            displayName = name(current.memberId),
            own = true,
            state = ownState,
            reason = if (ownState == BallotSlotState.NOT_APPLICABLE) ProxyCarryReason.TRANSFERRED else null,
        )
    if (secret) return listOf(own)
    val carried =
        VotingProxyStore
            .ofMeeting(meetingId)
            .filter {
                it[VotingProxyTable.holderMemberId] == current.memberId && it[VotingProxyTable.status] == VotingProxyStatus.ACTIVE
            }.map { proxy ->
                val grantor = proxy[VotingProxyTable.grantorMemberId]
                val facts = ProxyBallots.factsFor(proxyRow = proxy, electionRow = election, policy = policy)
                val verdict = VotingProxyRules.carriedBallotApplies(facts)
                val state =
                    when {
                        facts.grantorVoted -> BallotSlotState.CAST
                        verdict is CarryVerdict.NotApplicable -> BallotSlotState.NOT_APPLICABLE
                        else -> BallotSlotState.OPEN
                    }
                BallotSlotDto(
                    memberId = grantor.toString(),
                    displayName = name(grantor),
                    own = false,
                    state = state,
                    reason = (verdict as? CarryVerdict.NotApplicable)?.reason,
                )
            }.sortedWith(compareBy({ it.displayName.lowercase() }, { it.memberId }))
    return listOf(own) + carried
}

/** The voting proxies of a Sitzung as the Protokoll shows them. Must run inside a transaction. */
internal fun protocolProxies(meetingId: Uuid): List<ProtocolProxyDto> {
    val rows = VotingProxyStore.ofMeeting(meetingId)
    if (rows.isEmpty()) return emptyList()
    val ids = rows.flatMap { listOf(it[VotingProxyTable.grantorMemberId], it[VotingProxyTable.holderMemberId]) }.distinct()
    val names =
        MemberTable
            .selectAll()
            .where { MemberTable.id inList ids }
            .associate { it[MemberTable.id] to it[MemberTable.displayName] }
    return rows.map {
        ProtocolProxyDto(
            grantorDisplayName = names[it[VotingProxyTable.grantorMemberId]].orEmpty(),
            holderDisplayName = names[it[VotingProxyTable.holderMemberId]].orEmpty(),
            channel = it[VotingProxyTable.channel],
            paperPresentedAt = it[VotingProxyTable.paperPresentedAt],
            status = it[VotingProxyTable.status],
        )
    }
}
