package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/**
 * V1.9.402 -- voting proxy (Stimmrechtsübertragung). Whether a proxy is admissible depends on the statutes and the law; this application
 * only records and counts what the body declared. A proxy is WAITING until the meeting (or, for committees that admit them for all
 * meetings, the opening) lets it apply, ACTIVE while it applies, and ends as NOT_ADMITTED, REVOKED or ENDED.
 */
@Serializable
enum class VotingProxyStatus { WAITING, ACTIVE, NOT_ADMITTED, REVOKED, ENDED }

@Serializable
enum class VotingProxyStatusReason {
    MAX_LOWERED,
    NOT_ADMITTED_BY_BODY,
    NO_DECISION_BEFORE_FIRST_VOTE,
    MEETING_CANCELLED,
    MEETING_CLOSED,
    REVOKED_BY_GRANTOR,
    REVOKED_BY_RECORDER,
}

@Serializable
enum class VotingProxyChannel { PORTAL, PAPER }

/** How a committee admits proxies: by a resolution in every meeting, or once for all its meetings. */
@Serializable
enum class ProxyAdmissionMode { PER_MEETING, ALL_MEETINGS }

@Serializable
enum class ProxyAdmissionDecision { ADMITTED, NOT_ADMITTED }

/** Why a carried ballot cannot be cast right now (checks (a) to (f) of the carry rule). */
@Serializable
enum class ProxyCarryReason {
    GRANTOR_PRESENT,
    GRANTOR_VOTED,
    NOT_IN_ELECTORATE,
    HOLDER_NOT_PRESENT,
    HOLDER_NO_VOTING_RIGHT,
    EXCLUDED_DECISION,
    NOT_ACTIVE,

    /** Only for the caller's own slot: the vote has been transferred to a holder who is present. */
    TRANSFERRED,
}

@Serializable
enum class BallotSlotState { OPEN, CAST, NOT_APPLICABLE }

/** One vote the caller may cast in an open election: their own, or one carried for [memberId]. */
@Serializable
data class BallotSlotDto(
    val memberId: String,
    val displayName: String,
    val own: Boolean,
    val state: BallotSlotState,
    val reason: ProxyCarryReason? = null,
)

@Serializable
data class VotingProxyDto(
    val id: String,
    val meetingId: String,
    val grantorMemberId: String,
    val grantorDisplayName: String,
    val holderMemberId: String,
    val holderDisplayName: String,
    val status: VotingProxyStatus,
    val statusReason: VotingProxyStatusReason?,
    val channel: VotingProxyChannel,
    val declaredAt: LocalDateTime,
    val paperPresentedAt: LocalDateTime?,
    /** Display hint only; the server decides on every call. */
    val canRevoke: Boolean = false,
)

@Serializable
data class ProxyAdmissionDto(
    val decision: ProxyAdmissionDecision?,
    val max: Int?,
    val resolutionId: String?,
    val resolutionNumber: String?,
    val withoutResolution: Boolean,
    val decidedAt: LocalDateTime?,
)

@Serializable
data class ProxyResolutionRefDto(
    val id: String,
    val number: String,
    val title: String,
    val adopted: Boolean,
    val quorumResolution: Boolean,
)

@Serializable
data class VotingProxyOverviewDto(
    val meetingId: String,
    val enabled: Boolean,
    val maxPerHolder: Int,
    val admissionMode: ProxyAdmissionMode,
    val admission: ProxyAdmissionDto,
    val meetingOpened: Boolean,
    val meetingFinished: Boolean,
    val proxies: List<VotingProxyDto>,
    val canDeclare: Boolean,
    val canRecordPaper: Boolean,
    val canDecideAdmission: Boolean,
    /** Open proxies the caller currently holds in this meeting. */
    val ownHeldCount: Int,
    /** Resolutions of this meeting that can carry the admission decision; only filled when [canDecideAdmission]. */
    val resolutions: List<ProxyResolutionRefDto> = emptyList(),
)

/** Which field of the proxy forms a person search is for. */
@Serializable
enum class ProxyCandidateRole {
    HOLDER,
    GRANTOR,
}

@Serializable
data class PaperProxyInput(
    val meetingId: String,
    val grantorMemberId: String,
    val holderMemberId: String,
    val presentedAt: LocalDateTime,
)

@Serializable
data class ProxyAdmissionInput(
    val meetingId: String,
    val decision: ProxyAdmissionDecision,
    val max: Int? = null,
    val resolutionId: String? = null,
    val withoutResolution: Boolean = false,
)

/** One line of the proxy section of a Protokoll. */
@Serializable
data class ProtocolProxyDto(
    val grantorDisplayName: String,
    val holderDisplayName: String,
    val channel: VotingProxyChannel,
    val paperPresentedAt: LocalDateTime?,
    val status: VotingProxyStatus,
)

/** The decision-path settings of a committee (both functions are off by default). */
@Serializable
data class CommitteeDecisionSettingsInput(
    val proxyEnabled: Boolean,
    val proxyMaxPerHolder: Int = 1,
    val proxyAdmission: ProxyAdmissionMode = ProxyAdmissionMode.PER_MEETING,
    val writtenResolutionEnabled: Boolean,
    val writtenResolutionDefaultRule: WrittenResolutionRule = WrittenResolutionRule.UNANIMOUS_CONSENT,
    val writtenResolutionDefaultMajority: WrittenResolutionMajority? = null,
)
