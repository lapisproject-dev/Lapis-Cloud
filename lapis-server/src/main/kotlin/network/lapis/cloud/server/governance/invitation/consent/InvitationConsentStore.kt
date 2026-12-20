package network.lapis.cloud.server.governance.invitation.consent

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.forMemberUpdate
import network.lapis.cloud.server.db.generated.MemberInvitationMailConsentTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val CONCURRENT_CHANGE = "Die Einwilligung wurde gleichzeitig geändert. Bitte laden Sie die Seite neu."

/**
 * V1.9.378 -- the ONLY writer of the consent ledger (a tripwire test enforces it). Every function runs inside the caller's `transaction {}`.
 * A row is never deleted here; only the DSGVO erasure of its subject removes rows.
 */
internal object InvitationConsentStore {
    data class GrantResult(
        val consentId: Uuid,
        /** The row that was revoked because it was replaced. */
        val previousConsentId: Uuid?,
        /** `false` = an identical self-given consent already existed, nothing was written (and nothing is to be audited). */
        val changed: Boolean,
    )

    fun grant(
        memberId: Uuid,
        address: String,
        evidence: InvitationConsentEvidence,
        grantedOn: LocalDate,
        reference: String?,
        actor: Uuid,
        now: LocalDateTime,
    ): GrantResult {
        lockMember(memberId)
        val normalized = InvitationConsentPolicy.normalize(address)
        val active = activeRow(memberId)
        if (active != null &&
            evidence == InvitationConsentEvidence.SELF_ONLINE &&
            active[MemberInvitationMailConsentTable.evidence] == evidence &&
            active[MemberInvitationMailConsentTable.address] == normalized
        ) {
            return GrantResult(consentId = active[MemberInvitationMailConsentTable.id], previousConsentId = null, changed = false)
        }
        val id = Uuid.random()
        try {
            // The old row FIRST: the UNIQUE slot allows one active row per member.
            val previous =
                active?.let {
                    release(rowId = it[MemberInvitationMailConsentTable.id], actor = actor, evidence = evidence, now = now)
                    it[MemberInvitationMailConsentTable.id]
                }
            MemberInvitationMailConsentTable.insert {
                it[MemberInvitationMailConsentTable.id] = id
                it[MemberInvitationMailConsentTable.memberId] = memberId
                it[MemberInvitationMailConsentTable.address] = normalized
                it[MemberInvitationMailConsentTable.evidence] = evidence
                it[MemberInvitationMailConsentTable.grantedOn] = grantedOn
                it[MemberInvitationMailConsentTable.reference] = reference
                it[recordedAt] = now
                it[recordedBy] = actor
                it[revokedAt] = null
                it[revokedBy] = null
                it[revocationEvidence] = null
                it[activeMemberId] = memberId
            }
            return GrantResult(consentId = id, previousConsentId = previous, changed = true)
        } catch (e: ExposedSQLException) {
            // Never leak SQL text.
            throw ConflictException(CONCURRENT_CHANGE)
        }
    }

    /** The revoked row (id and evidence of the consent), or `null` when there was nothing to revoke (then nothing is audited). */
    fun revoke(
        memberId: Uuid,
        actor: Uuid,
        evidence: InvitationConsentEvidence,
        now: LocalDateTime,
    ): Uuid? {
        lockMember(memberId)
        val active = activeRow(memberId) ?: return null
        val id = active[MemberInvitationMailConsentTable.id]
        release(rowId = id, actor = actor, evidence = evidence, now = now)
        return id
    }

    /** Newest first. */
    fun history(memberId: Uuid): List<ResultRow> =
        MemberInvitationMailConsentTable
            .selectAll()
            .where { MemberInvitationMailConsentTable.memberId eq memberId }
            .orderBy(
                MemberInvitationMailConsentTable.recordedAt to SortOrder.DESC,
                MemberInvitationMailConsentTable.activeMemberId to SortOrder.ASC_NULLS_LAST,
            ).toList()

    private fun lockMember(memberId: Uuid) {
        MemberTable
            .select(MemberTable.id)
            .where { MemberTable.id eq memberId }
            .forMemberUpdate()
            .singleOrNull()
    }

    private fun activeRow(memberId: Uuid): ResultRow? =
        MemberInvitationMailConsentTable
            .selectAll()
            .where {
                (MemberInvitationMailConsentTable.memberId eq memberId) and MemberInvitationMailConsentTable.revokedAt.isNull()
            }.singleOrNull()

    private fun release(
        rowId: Uuid,
        actor: Uuid,
        evidence: InvitationConsentEvidence,
        now: LocalDateTime,
    ) {
        MemberInvitationMailConsentTable.update({ MemberInvitationMailConsentTable.id eq rowId }) {
            it[revokedAt] = now
            it[revokedBy] = actor
            it[revocationEvidence] = evidence
            it[activeMemberId] = null
        }
    }
}
