package network.lapis.cloud.server.governance.written

import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus

/** The decision of a written resolution; `null` from [WrittenResolutionRules.decide] means "still open". */
internal data class WrittenOutcome(
    val status: WrittenResolutionStatus,
    val reason: WrittenResolutionNotReachedReason? = null,
)

/** V1.9.402 -- the pure rules of a written resolution. No interim result is ever computed. */
internal object WrittenResolutionRules {
    fun decide(
        rule: WrittenResolutionRule,
        majority: WrittenResolutionMajority?,
        electorate: Int,
        yes: Int,
        no: Int,
        abstain: Int,
        deadlinePassed: Boolean,
        electorateChanged: Boolean,
    ): WrittenOutcome? {
        if (electorateChanged) return notReached(WrittenResolutionNotReachedReason.ELECTORATE_CHANGED)
        val answered = yes + no + abstain
        return when (rule) {
            WrittenResolutionRule.UNANIMOUS_CONSENT ->
                when {
                    no > 0 || abstain > 0 -> notReached(WrittenResolutionNotReachedReason.REFUSED)
                    yes == electorate -> WrittenOutcome(status = WrittenResolutionStatus.ADOPTED)
                    deadlinePassed -> notReached(WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES)
                    else -> null
                }
            WrittenResolutionRule.ALL_VOTE_MAJORITY ->
                when {
                    answered == electorate ->
                        WrittenOutcome(
                            status =
                                if (hasMajority(majority = requireNotNull(majority), yes = yes, no = no)) {
                                    WrittenResolutionStatus.ADOPTED
                                } else {
                                    WrittenResolutionStatus.REJECTED
                                },
                        )
                    deadlinePassed -> notReached(WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES)
                    else -> null
                }
        }
    }

    /** The basis of the majority are the Yes and No votes; abstentions do not count. A tie and no vote at all are a rejection. */
    fun hasMajority(
        majority: WrittenResolutionMajority,
        yes: Int,
        no: Int,
    ): Boolean {
        val basis = (yes + no).toLong()
        if (basis == 0L) return false
        return when (majority) {
            WrittenResolutionMajority.SIMPLE -> yes > no
            WrittenResolutionMajority.TWO_THIRDS -> 3L * yes >= 2L * basis && yes > no
            WrittenResolutionMajority.THREE_QUARTERS -> 4L * yes >= 3L * basis
        }
    }

    private fun notReached(reason: WrittenResolutionNotReachedReason) =
        WrittenOutcome(status = WrittenResolutionStatus.NOT_REACHED, reason = reason)
}
