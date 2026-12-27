package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/**
 * V1.9.402 -- written resolution (Umlaufbeschluss). Whether this procedure is admissible depends on the statutes and the law; this
 * application does not assess it.
 */
@Serializable
enum class WrittenResolutionRule {
    /** Every member of the frozen circle has to consent; one No or abstention ends it. */
    UNANIMOUS_CONSENT,

    /** Every member has to answer, then the majority of Yes and No decides. */
    ALL_VOTE_MAJORITY,
}

@Serializable
enum class WrittenResolutionMajority { SIMPLE, TWO_THIRDS, THREE_QUARTERS }

@Serializable
enum class WrittenResolutionStatus { OPEN, ADOPTED, REJECTED, NOT_REACHED }

@Serializable
enum class WrittenResolutionNotReachedReason { REFUSED, DEADLINE_MISSING_VOTES, ELECTORATE_CHANGED }

@Serializable
data class WrittenResolutionSummaryDto(
    val id: String,
    val committeeId: String,
    val committeeName: String,
    val title: String,
    val status: WrittenResolutionStatus,
    val startedAt: LocalDateTime,
    val closesAt: LocalDateTime,
    /** The caller belongs to the circle, has not answered and the resolution is still open. */
    val ownAnswerMissing: Boolean,
)

@Serializable
data class WrittenResolutionDto(
    val id: String,
    val committeeId: String,
    val committeeName: String,
    val title: String,
    val text: String,
    val rule: WrittenResolutionRule,
    val majority: WrittenResolutionMajority?,
    val status: WrittenResolutionStatus,
    val notReachedReason: WrittenResolutionNotReachedReason?,
    val startedByDisplayName: String,
    val startedAt: LocalDateTime,
    val closesAt: LocalDateTime,
    val electorateFrozenAt: LocalDateTime,
    val electorateCount: Int,
    val decidedAt: LocalDateTime?,
    /** The four figures are filled after the decision only. */
    val votesYes: Int?,
    val votesNo: Int?,
    val votesAbstain: Int?,
    val votesMissing: Int?,
    val resolutionNumber: String?,
    val ownAnswer: ElectionAnswer?,
    val canVote: Boolean,
    /** Number of members who have answered; only for the starter, the chair of the committee and the board, while open. */
    val participationCount: Int?,
)

@Serializable
data class WrittenResolutionCommitteeDto(
    val id: String,
    val name: String,
    val defaultRule: WrittenResolutionRule,
    val defaultMajority: WrittenResolutionMajority?,
)

@Serializable
data class WrittenResolutionInput(
    val committeeId: String,
    val title: String,
    val text: String,
    val rule: WrittenResolutionRule,
    val majority: WrittenResolutionMajority? = null,
    val closesAt: LocalDateTime,
)
