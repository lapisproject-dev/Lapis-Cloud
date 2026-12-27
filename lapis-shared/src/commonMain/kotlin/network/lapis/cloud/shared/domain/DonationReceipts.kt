package network.lapis.cloud.shared.domain

import dev.kilua.rpc.types.Decimal
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

// V1.9.400 -- the register of donation receipts and the annual collective receipts ("Sammelbestaetigungen").

@Serializable
enum class DonationReceiptKind { SINGLE, COLLECTIVE }

/** Shown on a journal entry that is certified. [collectiveReceiptYear] only for [DonationReceiptKind.COLLECTIVE]. */
@Serializable
data class DonationReceiptStatusDto(
    val kind: DonationReceiptKind,
    val date: LocalDate,
    val collectiveReceiptYear: Int? = null,
)

@Serializable
enum class CollectiveReceiptRunState { RUNNING, COMPLETED, ABORTED }

@Serializable
enum class CollectiveReceiptState { PLANNED, ISSUED, SKIPPED, EXCLUDED }

@Serializable
enum class CollectiveReceiptSkipReason { CHANGED, NO_ADDRESS, NO_TAX_EXEMPTION, NOTHING_LEFT }

@Serializable
enum class CollectiveReceiptLegacyDecision { INCLUDE, EXCLUDE }

@Serializable
enum class CollectiveReceiptExclusionReason { SINGLE, COLLECTIVE, REVERSED_PAIR, NO_INCOME }

@Serializable
data class CollectiveReceiptRunDto(
    val id: String,
    val year: Int,
    val state: CollectiveReceiptRunState,
    val startedAt: LocalDateTime,
    val finishedAt: LocalDateTime? = null,
    val donorCount: Int,
    val entryCount: Int,
    val issuedCount: Int,
    val skippedCount: Int,
    val plannedCount: Int,
    val excludedCount: Int,
    val totalAmount: Decimal,
)

@Serializable
data class CollectiveReceiptOverviewDto(
    val enabled: Boolean,
    val taxExemptionConfigured: Boolean,
    val years: List<Int>,
    val runs: List<CollectiveReceiptRunDto>,
)

@Serializable
data class CollectiveReceiptPreviewQuery(
    val year: Int,
    val afterDonorId: String? = null,
    val limit: Int = 100,
)

@Serializable
data class CollectiveReceiptDonorPreviewDto(
    val donorMemberId: String,
    val donorDisplayName: String,
    val totalAmount: Decimal,
    val entryCount: Int,
    val legacyWarning: Boolean,
    val noAddress: Boolean,
)

@Serializable
data class CollectiveReceiptExclusionDto(
    val reason: CollectiveReceiptExclusionReason,
    val count: Int,
)

@Serializable
data class CollectiveReceiptPreviewDto(
    val year: Int,
    val donorCount: Int,
    val entryCount: Int,
    val totalAmount: Decimal,
    val exclusions: List<CollectiveReceiptExclusionDto>,
    val donors: List<CollectiveReceiptDonorPreviewDto>,
    val nextAfterDonorId: String? = null,
    /** Every donor that needs an explicit legacy decision, independent of the page. */
    val legacyDonors: List<CollectiveReceiptDonorPreviewDto>,
    val fingerprint: String,
    val computedAt: LocalDateTime,
)

@Serializable
data class CollectiveReceiptDecisionInput(
    val donorMemberId: String,
    val decision: CollectiveReceiptLegacyDecision,
)

@Serializable
data class CollectiveReceiptRunInput(
    val year: Int,
    val fingerprint: String,
    val decisions: List<CollectiveReceiptDecisionInput> = emptyList(),
    val requestId: String,
)

@Serializable
data class CollectiveReceiptPageQuery(
    val afterId: String? = null,
    val limit: Int = 100,
)

@Serializable
data class CollectiveReceiptRowDto(
    val id: String,
    val donorMemberId: String,
    val donorDisplayName: String,
    val state: CollectiveReceiptState,
    val skipReason: CollectiveReceiptSkipReason? = null,
    val totalAmount: Decimal,
    val entryCount: Int,
    val issuedAt: LocalDateTime? = null,
    val mailQueuedAt: LocalDateTime? = null,
    val postalStatus: PostalDeliveryStatus? = null,
    val hasEmail: Boolean,
    val hasAddress: Boolean,
)

@Serializable
data class CollectiveReceiptPageDto(
    val rows: List<CollectiveReceiptRowDto>,
    val nextAfterId: String? = null,
)

@Serializable
data class CollectiveReceiptSelection(
    val runId: String,
    val receiptIds: List<String>,
)

@Serializable
data class CollectiveReceiptDispatchResultDto(
    val queued: Int,
    val skipped: Int,
)

@Serializable
data class MyCollectiveReceiptDto(
    val id: String,
    val year: Int,
    val issuedAt: LocalDateTime,
    val totalAmount: Decimal,
    val entryCount: Int,
)

/** V1.9.400 -- download route of an archived collective receipt (session cookie; only the donor or the finance roles). */
fun collectiveReceiptPdfPath(receiptId: String): String = "/api/donation-receipts/collective/$receiptId.pdf"
