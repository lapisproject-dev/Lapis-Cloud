package network.lapis.cloud.shared.rpc

import dev.kilua.rpc.annotations.RpcService
import network.lapis.cloud.shared.domain.CollectiveReceiptDispatchResultDto
import network.lapis.cloud.shared.domain.CollectiveReceiptOverviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPageDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPageQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewDto
import network.lapis.cloud.shared.domain.CollectiveReceiptPreviewQuery
import network.lapis.cloud.shared.domain.CollectiveReceiptRunDto
import network.lapis.cloud.shared.domain.CollectiveReceiptRunInput
import network.lapis.cloud.shared.domain.CollectiveReceiptSelection
import network.lapis.cloud.shared.domain.MyCollectiveReceiptDto
import network.lapis.cloud.shared.domain.PostalDeliveryLogDto

/**
 * V1.9.400 (audit F08) -- annual collective donation receipts. Registered LAST (Kilua route ids are positional); new methods go to the END.
 * Overview and preview: TREASURER, BOARD, ADMIN. Start and dispatch: TREASURER, ADMIN. [listMyCollectiveReceipts]: every signed-in member.
 */
@RpcService
interface IDonationReceiptService {
    suspend fun getCollectiveReceiptOverview(): CollectiveReceiptOverviewDto

    suspend fun previewCollectiveReceipts(query: CollectiveReceiptPreviewQuery): CollectiveReceiptPreviewDto

    suspend fun startCollectiveReceiptRun(input: CollectiveReceiptRunInput): CollectiveReceiptRunDto

    suspend fun getCollectiveReceiptRun(runId: String): CollectiveReceiptRunDto

    suspend fun listCollectiveReceipts(
        runId: String,
        query: CollectiveReceiptPageQuery,
    ): CollectiveReceiptPageDto

    suspend fun sendCollectiveReceiptMails(input: CollectiveReceiptSelection): CollectiveReceiptDispatchResultDto

    suspend fun dispatchCollectiveReceiptsByPost(input: CollectiveReceiptSelection): List<PostalDeliveryLogDto>

    suspend fun listMyCollectiveReceipts(): List<MyCollectiveReceiptDto>
}
