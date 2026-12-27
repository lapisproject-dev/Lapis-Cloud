package network.lapis.cloud.server.governance.proxy

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.ProxyCarryReason
import network.lapis.cloud.shared.domain.VotingProxyStatus
import kotlin.uuid.Uuid

/** What decides the order of the proxies of one holder (rule R1a). */
internal data class ProxyOrderKey(
    val id: Uuid,
    val declaredAt: LocalDateTime,
    val paperPresentedAt: LocalDateTime?,
)

/** The facts about one proxy and one decision. */
internal data class CarryFacts(
    val status: VotingProxyStatus,
    val grantorPresent: Boolean,
    val grantorVoted: Boolean,
    val grantorInElectorate: Boolean,
    val holderPresent: Boolean,
    val holderHasVotingRight: Boolean,
    val excludedDecision: Boolean,
)

internal sealed interface CarryVerdict {
    data object Ok : CarryVerdict

    data class NotApplicable(
        val reason: ProxyCarryReason,
    ) : CarryVerdict
}

/** V1.9.402 -- the pure rules of the voting proxy (no database). */
internal object VotingProxyRules {
    fun admissionEffectiveMax(
        committeeMax: Int,
        meetingMax: Int?,
    ): Int = if (meetingMax == null) committeeMax else minOf(committeeMax, meetingMax)

    /** R1a: the proxies of ONE holder, split into the admitted first [max] and the rest. The earlier presentation wins. */
    fun selectAdmittedByPrecedence(
        proxies: List<ProxyOrderKey>,
        max: Int,
    ): Pair<List<Uuid>, List<Uuid>> {
        val ordered =
            proxies.sortedWith(
                compareBy({ it.paperPresentedAt ?: it.declaredAt }, { it.declaredAt }, { it.id.toString() }),
            )
        return ordered.take(max).map { it.id } to ordered.drop(max).map { it.id }
    }

    /** Whether the holder may cast the carried ballot now; checks in a fixed order. */
    fun carriedBallotApplies(f: CarryFacts): CarryVerdict {
        val reason =
            when {
                f.status != VotingProxyStatus.ACTIVE -> ProxyCarryReason.NOT_ACTIVE
                f.excludedDecision -> ProxyCarryReason.EXCLUDED_DECISION
                !f.grantorInElectorate -> ProxyCarryReason.NOT_IN_ELECTORATE
                f.grantorPresent -> ProxyCarryReason.GRANTOR_PRESENT
                f.grantorVoted -> ProxyCarryReason.GRANTOR_VOTED
                !f.holderPresent -> ProxyCarryReason.HOLDER_NOT_PRESENT
                !f.holderHasVotingRight -> ProxyCarryReason.HOLDER_NO_VOTING_RIGHT
                else -> return CarryVerdict.Ok
            }
        return CarryVerdict.NotApplicable(reason)
    }

    /** R3/R3b/R3c: the grantor may not vote themselves while the proxy applies; as soon as one condition falls away they may. */
    fun ownBallotBlockedByProxy(f: CarryFacts): Boolean =
        f.status == VotingProxyStatus.ACTIVE &&
            !f.excludedDecision &&
            !f.grantorPresent &&
            f.holderPresent &&
            f.holderHasVotingRight
}
