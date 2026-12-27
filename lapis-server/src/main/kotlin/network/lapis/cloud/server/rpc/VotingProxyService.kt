package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import network.lapis.cloud.server.governance.proxy.VotingProxyOperations
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.messaging.DirectMessageRateLimiter
import network.lapis.cloud.server.security.governanceReader
import network.lapis.cloud.shared.domain.MemberPickPageDto
import network.lapis.cloud.shared.domain.PaperProxyInput
import network.lapis.cloud.shared.domain.ProxyAdmissionInput
import network.lapis.cloud.shared.domain.ProxyCandidateRole
import network.lapis.cloud.shared.domain.VotingProxyOverviewDto
import network.lapis.cloud.shared.rpc.IVotingProxyService
import network.lapis.cloud.shared.rpc.NotFoundException
import network.lapis.cloud.shared.rpc.SearchRateLimitedException
import kotlin.uuid.Uuid

/** V1.9.402 -- thin RPC shell of [VotingProxyOperations]. */
class VotingProxyService(
    private val call: ApplicationCall,
    votingRightPolicy: VotingRightPolicy,
    private val searchRateLimiter: DirectMessageRateLimiter,
) : IVotingProxyService {
    private val operations = VotingProxyOperations(votingRightPolicy)

    override suspend fun getVotingProxies(meetingId: String): VotingProxyOverviewDto {
        val current = governanceReader(call)
        return operations.overview(current = current, meetingId = meetingId.parseUuidOrNotFound("Meeting"))
    }

    override suspend fun searchProxyCandidates(
        meetingId: String,
        role: ProxyCandidateRole,
        query: String,
    ): MemberPickPageDto {
        val current = governanceReader(call)
        // The budget of the message search (one instance), so this is no second way through the member list. Outside any transaction.
        if (!searchRateLimiter.checkAndRecordSearch(current.memberId)) throw SearchRateLimitedException()
        return operations.searchCandidates(
            current = current,
            meetingId = meetingId.parseUuidOrNotFound("Meeting"),
            role = role,
            rawQuery = query,
        )
    }

    override suspend fun declareProxy(
        meetingId: String,
        holderMemberId: String,
    ): VotingProxyOverviewDto {
        val current = governanceReader(call)
        return operations.declare(
            current = current,
            meetingId = meetingId.parseUuidOrNotFound("Meeting"),
            holderId = holderMemberId.parseUuidOrNotFound("Member"),
        )
    }

    override suspend fun recordPaperProxy(input: PaperProxyInput): VotingProxyOverviewDto {
        val current = governanceReader(call)
        return operations.recordPaper(current = current, meetingId = input.meetingId.parseUuidOrNotFound("Meeting"), input = input)
    }

    override suspend fun revokeProxy(proxyId: String): VotingProxyOverviewDto {
        val current = governanceReader(call)
        val id = runCatching { Uuid.parse(proxyId) }.getOrElse { throw NotFoundException("Voting proxy not found") }
        return operations.revoke(current = current, proxyId = id)
    }

    override suspend fun decideProxyAdmission(input: ProxyAdmissionInput): VotingProxyOverviewDto {
        val current = governanceReader(call)
        return operations.decideAdmission(
            current = current,
            meetingId = input.meetingId.parseUuidOrNotFound("Meeting"),
            input = input,
        )
    }
}
