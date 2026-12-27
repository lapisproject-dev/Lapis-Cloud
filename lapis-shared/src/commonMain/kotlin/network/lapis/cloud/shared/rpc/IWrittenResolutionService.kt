package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.WrittenResolutionCommitteeDto
import network.lapis.cloud.shared.domain.WrittenResolutionDto
import network.lapis.cloud.shared.domain.WrittenResolutionInput
import network.lapis.cloud.shared.domain.WrittenResolutionSummaryDto

/** V1.9.402 -- written resolutions (Umlaufbeschlüsse). Figures are never returned before the decision. */
@RpcService
interface IWrittenResolutionService {
    suspend fun listWrittenResolutions(committeeId: String?): List<WrittenResolutionSummaryDto>

    suspend fun getWrittenResolution(id: String): WrittenResolutionDto

    /** The committees with the function switched on in which the caller may start one. */
    suspend fun listWrittenResolutionCommittees(): List<WrittenResolutionCommitteeDto>

    /** How many members the circle would have if started now. */
    suspend fun previewWrittenResolutionElectorate(committeeId: String): Int

    suspend fun startWrittenResolution(input: WrittenResolutionInput): WrittenResolutionDto

    suspend fun castWrittenResolutionBallot(
        id: String,
        answer: ElectionAnswer,
    ): WrittenResolutionDto
}
