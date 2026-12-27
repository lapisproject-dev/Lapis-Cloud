package network.lapis.cloud.server.governance.written

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus

/** V1.9.402 -- the truth table of both rules of a written resolution. */
class WrittenResolutionRulesTest :
    FunSpec({
        fun unanimous(
            yes: Int,
            no: Int = 0,
            abstain: Int = 0,
            deadline: Boolean = false,
            changed: Boolean = false,
        ) = WrittenResolutionRules.decide(
            rule = WrittenResolutionRule.UNANIMOUS_CONSENT,
            majority = null,
            electorate = 3,
            yes = yes,
            no = no,
            abstain = abstain,
            deadlinePassed = deadline,
            electorateChanged = changed,
        )

        fun allVote(
            majority: WrittenResolutionMajority,
            yes: Int,
            no: Int,
            abstain: Int = 0,
            electorate: Int = yes + no + abstain,
            deadline: Boolean = false,
        ) = WrittenResolutionRules.decide(
            rule = WrittenResolutionRule.ALL_VOTE_MAJORITY,
            majority = majority,
            electorate = electorate,
            yes = yes,
            no = no,
            abstain = abstain,
            deadlinePassed = deadline,
            electorateChanged = false,
        )

        val adopted = WrittenOutcome(status = WrittenResolutionStatus.ADOPTED)
        val rejected = WrittenOutcome(status = WrittenResolutionStatus.REJECTED)

        fun notReached(reason: WrittenResolutionNotReachedReason) =
            WrittenOutcome(status = WrittenResolutionStatus.NOT_REACHED, reason = reason)

        test("unanimous consent") {
            unanimous(yes = 2) shouldBe null
            unanimous(yes = 3) shouldBe adopted
            unanimous(yes = 2, no = 1) shouldBe notReached(WrittenResolutionNotReachedReason.REFUSED)
            unanimous(yes = 0, abstain = 1) shouldBe notReached(WrittenResolutionNotReachedReason.REFUSED)
            unanimous(yes = 2, deadline = true) shouldBe notReached(WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES)
            unanimous(yes = 3, deadline = true) shouldBe adopted
            unanimous(yes = 3, changed = true) shouldBe notReached(WrittenResolutionNotReachedReason.ELECTORATE_CHANGED)
        }

        test("everybody votes: no interim result, the deadline with missing votes never adopts") {
            allVote(WrittenResolutionMajority.SIMPLE, yes = 3, no = 0, electorate = 4) shouldBe null
            allVote(WrittenResolutionMajority.SIMPLE, yes = 3, no = 0, electorate = 4, deadline = true) shouldBe
                notReached(WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES)
        }

        test("majorities count Yes and No only; a tie and no vote at all reject") {
            allVote(WrittenResolutionMajority.SIMPLE, yes = 2, no = 1, abstain = 5) shouldBe adopted
            allVote(WrittenResolutionMajority.SIMPLE, yes = 2, no = 2) shouldBe rejected
            allVote(WrittenResolutionMajority.SIMPLE, yes = 0, no = 0, abstain = 3) shouldBe rejected
            allVote(WrittenResolutionMajority.TWO_THIRDS, yes = 6, no = 3) shouldBe adopted
            allVote(WrittenResolutionMajority.TWO_THIRDS, yes = 5, no = 3) shouldBe rejected
            allVote(WrittenResolutionMajority.THREE_QUARTERS, yes = 3, no = 1) shouldBe adopted
            allVote(WrittenResolutionMajority.THREE_QUARTERS, yes = 5, no = 3) shouldBe rejected
        }
    })
