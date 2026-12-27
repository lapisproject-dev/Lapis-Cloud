package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/** V1.9.399 -- state of one calendar year in the close workflow. */
@Serializable
enum class FiscalYearState { OPEN, CLOSE_REQUESTED, CLOSED, REOPENED }

/** V1.9.399. The `can*` flags are decided by the server for the calling person; the client decides nothing itself. */
@Serializable
data class FiscalYearRowDto(
    val year: Int,
    val state: FiscalYearState,
    val version: Int? = null,
    val postedCount: Int = 0,
    val draftCount: Int = 0,
    val requestedByDisplayName: String? = null,
    val requestedAt: LocalDateTime? = null,
    val requestNote: String? = null,
    val confirmedByDisplayName: String? = null,
    val confirmedAt: LocalDateTime? = null,
    val reopenedByDisplayName: String? = null,
    val reopenedAt: LocalDateTime? = null,
    val reopenReason: String? = null,
    val canRequest: Boolean = false,
    val canConfirm: Boolean = false,
    val canReject: Boolean = false,
    val canWithdraw: Boolean = false,
    val canReopen: Boolean = false,
)

@Serializable
data class FiscalYearOverviewDto(
    val lockedThrough: LocalDate? = null,
    val years: List<FiscalYearRowDto> = emptyList(),
)

/** V1.9.399 -- fresh numbers for the request and confirm dialogs. */
@Serializable
data class FiscalYearClosePreviewDto(
    val year: Int,
    val postedCount: Int,
    val draftCount: Int,
    val unbalancedPostedCount: Int,
    val requestedPostedCount: Int? = null,
    val requestedDraftCount: Int? = null,
    val changedSinceRequest: Boolean = false,
)

/** V1.9.404 -- one kind of step in the history of a fiscal year. */
@Serializable
enum class FiscalYearCloseEvent { REQUESTED, WITHDRAWN, REJECTED, CONFIRMED, REOPENED }

/** V1.9.404. No member ids: [actorDisplayName] is null when the person is gone. */
@Serializable
data class FiscalYearHistoryEventDto(
    val event: FiscalYearCloseEvent,
    val actorDisplayName: String? = null,
    val actorRole: AccountRole? = null,
    val occurredAt: LocalDateTime,
    val note: String? = null,
    val postedCount: Int? = null,
    val draftCount: Int? = null,
)

/** V1.9.404 -- newest first; [truncated] when older entries are not included. */
@Serializable
data class FiscalYearHistoryDto(
    val year: Int,
    val events: List<FiscalYearHistoryEventDto> = emptyList(),
    val truncated: Boolean = false,
)
