package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.MemberPickPageDto
import network.lapis.cloud.shared.domain.PaperProxyInput
import network.lapis.cloud.shared.domain.ProxyAdmissionInput
import network.lapis.cloud.shared.domain.ProxyCandidateRole
import network.lapis.cloud.shared.domain.VotingProxyOverviewDto

/**
 * V1.9.402 -- voting proxies of a meeting. Every method answers with the fresh overview. A carried ballot is cast through
 * [IElectionService.castElectionBallot] with `onBehalfOfMemberId` (open elections only).
 */
@RpcService
interface IVotingProxyService {
    suspend fun getVotingProxies(meetingId: String): VotingProxyOverviewDto

    /** Name search for the proxy forms; never a list of the electorate. */
    suspend fun searchProxyCandidates(
        meetingId: String,
        role: ProxyCandidateRole,
        query: String,
    ): MemberPickPageDto

    suspend fun declareProxy(
        meetingId: String,
        holderMemberId: String,
    ): VotingProxyOverviewDto

    suspend fun recordPaperProxy(input: PaperProxyInput): VotingProxyOverviewDto

    suspend fun revokeProxy(proxyId: String): VotingProxyOverviewDto

    suspend fun decideProxyAdmission(input: ProxyAdmissionInput): VotingProxyOverviewDto
}
