package network.lapis.cloud.server.governance.proxy

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.ProxyCarryReason
import network.lapis.cloud.shared.domain.VotingProxyStatus
import kotlin.uuid.Uuid

/** V1.9.402 -- the pure rules of the voting proxy. */
class VotingProxyRulesTest :
    FunSpec({
        val ok =
            CarryFacts(
                status = VotingProxyStatus.ACTIVE,
                grantorPresent = false,
                grantorVoted = false,
                grantorInElectorate = true,
                holderPresent = true,
                holderHasVotingRight = true,
                excludedDecision = false,
            )

        fun refused(reason: ProxyCarryReason) = CarryVerdict.NotApplicable(reason)

        test("a carried ballot applies only when every condition holds") {
            VotingProxyRules.carriedBallotApplies(ok) shouldBe CarryVerdict.Ok
            mapOf(
                ok.copy(status = VotingProxyStatus.WAITING) to ProxyCarryReason.NOT_ACTIVE,
                ok.copy(status = VotingProxyStatus.REVOKED) to ProxyCarryReason.NOT_ACTIVE,
                ok.copy(excludedDecision = true) to ProxyCarryReason.EXCLUDED_DECISION,
                ok.copy(grantorInElectorate = false) to ProxyCarryReason.NOT_IN_ELECTORATE,
                ok.copy(grantorPresent = true) to ProxyCarryReason.GRANTOR_PRESENT,
                ok.copy(grantorVoted = true) to ProxyCarryReason.GRANTOR_VOTED,
                ok.copy(holderPresent = false) to ProxyCarryReason.HOLDER_NOT_PRESENT,
                ok.copy(holderHasVotingRight = false) to ProxyCarryReason.HOLDER_NO_VOTING_RIGHT,
            ).forEach { (facts, reason) -> VotingProxyRules.carriedBallotApplies(facts) shouldBe refused(reason) }
        }

        test("the grantor is blocked exactly while the proxy applies (R3, R3b, R3c)") {
            VotingProxyRules.ownBallotBlockedByProxy(ok) shouldBe true
            listOf(
                ok.copy(status = VotingProxyStatus.WAITING),
                ok.copy(grantorPresent = true),
                ok.copy(holderPresent = false),
                ok.copy(holderHasVotingRight = false),
                ok.copy(excludedDecision = true),
            ).forEach { VotingProxyRules.ownBallotBlockedByProxy(it) shouldBe false }
        }

        test("precedence: earlier presentation wins, then the declaration, then the id") {
            fun key(
                n: Int,
                declared: Int,
                presented: Int? = null,
            ) = ProxyOrderKey(
                id = Uuid.parse("00000000-0000-0000-0000-00000000000$n"),
                declaredAt = LocalDateTime(2030, 1, 1, declared, 0),
                paperPresentedAt = presented?.let { LocalDateTime(2030, 1, 1, it, 0) },
            )
            val portalEarly = key(1, declared = 10)
            val paperPresentedEarliest = key(2, declared = 20, presented = 8)
            val tieB = key(4, declared = 11)
            val tieA = key(3, declared = 11)
            val (admitted, rest) =
                VotingProxyRules.selectAdmittedByPrecedence(proxies = listOf(tieB, portalEarly, tieA, paperPresentedEarliest), max = 3)
            admitted shouldBe listOf(paperPresentedEarliest.id, portalEarly.id, tieA.id)
            rest shouldBe listOf(tieB.id)
        }

        test("the meeting cannot raise the committee maximum") {
            VotingProxyRules.admissionEffectiveMax(committeeMax = 2, meetingMax = null) shouldBe 2
            VotingProxyRules.admissionEffectiveMax(committeeMax = 2, meetingMax = 5) shouldBe 2
            VotingProxyRules.admissionEffectiveMax(committeeMax = 5, meetingMax = 2) shouldBe 2
        }
    })
