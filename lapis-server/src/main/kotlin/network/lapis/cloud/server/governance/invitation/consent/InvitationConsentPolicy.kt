package network.lapis.cloud.server.governance.invitation.consent

import network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.domain.InvitationConsentGap
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** V1.9.378 -- the ONLY place that decides whether a member may be invited by e-mail. */
internal object InvitationConsentPolicy {
    /** Ledger address and current address are ALWAYS compared through this. */
    fun normalize(address: String): String = address.trim().lowercase()

    data class MemberFacts(
        val memberId: Uuid,
        val email: String,
        val emailVerified: Boolean,
    )

    private const val CHUNK = 1000

    /** `null` = valid, or not required. Only for members that HAVE an address (no address wins and is checked before). Caller's transaction. */
    fun gap(
        facts: MemberFacts,
        settings: InvitationConsentSwitch.State,
        required: Boolean = settings.required,
    ): InvitationConsentGap? = gaps(members = listOf(facts), settings = settings, required = required)[facts.memberId]

    /** Batch form of [gap]: one query per [CHUNK] members, never one per member. */
    fun gaps(
        members: List<MemberFacts>,
        settings: InvitationConsentSwitch.State,
        required: Boolean = settings.required,
    ): Map<Uuid, InvitationConsentGap?> {
        if (!required) return members.associate { it.memberId to null }
        val rows =
            members
                .map { it.memberId }
                .chunked(CHUNK)
                .flatMap { ids ->
                    MemberInvitationMailConsentTable
                        .selectAll()
                        .where { MemberInvitationMailConsentTable.memberId inList ids }
                        .toList()
                }.groupBy { it[MemberInvitationMailConsentTable.memberId] }
        return members.associate { it.memberId to decide(facts = it, rows = rows[it.memberId].orEmpty(), settings = settings) }
    }

    private fun decide(
        facts: MemberFacts,
        rows: List<ResultRow>,
        settings: InvitationConsentSwitch.State,
    ): InvitationConsentGap? {
        val active =
            rows.singleOrNull { it[MemberInvitationMailConsentTable.revokedAt] == null }
                ?: return if (rows.isEmpty()) InvitationConsentGap.NONE else InvitationConsentGap.REVOKED
        return when {
            normalize(active[MemberInvitationMailConsentTable.address]) != normalize(facts.email) -> InvitationConsentGap.ADDRESS_CHANGED
            active[MemberInvitationMailConsentTable.evidence] == InvitationConsentEvidence.SELF_ONLINE && !settings.onlineAccepted ->
                InvitationConsentGap.ONLINE_NOT_ACCEPTED
            else -> null
        }
    }
}
