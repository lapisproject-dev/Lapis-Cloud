package network.lapis.cloud.server.rpc

import io.ktor.server.application.ApplicationCall
import network.lapis.cloud.server.governance.written.WrittenResolutionOperations
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.governanceReader
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.WrittenResolutionCommitteeDto
import network.lapis.cloud.shared.domain.WrittenResolutionDto
import network.lapis.cloud.shared.domain.WrittenResolutionInput
import network.lapis.cloud.shared.domain.WrittenResolutionSummaryDto
import network.lapis.cloud.shared.rpc.IWrittenResolutionService
import network.lapis.cloud.shared.rpc.NotFoundException
import kotlin.uuid.Uuid

/** V1.9.402 -- thin RPC shell of [WrittenResolutionOperations]. */
class WrittenResolutionService(
    private val call: ApplicationCall,
    votingRightPolicy: VotingRightPolicy,
) : IWrittenResolutionService {
    private val operations = WrittenResolutionOperations(votingRightPolicy)

    override suspend fun listWrittenResolutions(committeeId: String?): List<WrittenResolutionSummaryDto> {
        val current = governanceReader(call)
        return operations.list(current = current, committeeId = committeeId?.parseUuidOrNotFound("Committee"))
    }

    override suspend fun getWrittenResolution(id: String): WrittenResolutionDto {
        val current = governanceReader(call)
        return operations.get(current = current, id = parse(id))
    }

    override suspend fun listWrittenResolutionCommittees(): List<WrittenResolutionCommitteeDto> =
        operations.committees(governanceReader(call))

    override suspend fun previewWrittenResolutionElectorate(committeeId: String): Int {
        val current = governanceReader(call)
        return operations.previewElectorate(current = current, committeeId = committeeId.parseUuidOrNotFound("Committee"))
    }

    override suspend fun startWrittenResolution(input: WrittenResolutionInput): WrittenResolutionDto {
        val current = governanceReader(call)
        return operations.start(current = current, committeeId = input.committeeId.parseUuidOrNotFound("Committee"), input = input)
    }

    override suspend fun castWrittenResolutionBallot(
        id: String,
        answer: ElectionAnswer,
    ): WrittenResolutionDto {
        val current = governanceReader(call)
        return operations.cast(current = current, id = parse(id), answer = answer)
    }

    private fun parse(id: String): Uuid =
        runCatching { Uuid.parse(id) }.getOrElse { throw NotFoundException(WrittenResolutionOperations.NOT_FOUND) }
}
