package network.lapis.cloud.server.governance.proxy

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import kotlin.uuid.Uuid

internal enum class VotingProxyAuditKind { DECLARE, PAPER_RECORD, REVOKE, ADMIT, NOT_ADMIT, AUTO_EXPIRE }

/** Ids and states only, never a name. */
@Serializable
internal data class VotingProxyAuditSnapshot(
    val kind: String,
    val meetingId: String,
    val grantorMemberId: String,
    val holderMemberId: String,
    val status: String,
    val reason: String? = null,
)

@Serializable
internal data class ProxyAdmissionAuditSnapshot(
    val kind: String,
    val decision: String,
    val max: Int? = null,
    val resolutionId: String? = null,
    val withoutResolution: Boolean = false,
)

/** One pending entry. It is written as the LAST operation of the caller's transaction (audit chain lock). */
internal data class PendingProxyAudit(
    val proxyId: Uuid,
    val create: Boolean,
    val snapshot: VotingProxyAuditSnapshot,
)

internal fun List<PendingProxyAudit>.record(actor: CurrentMember?) {
    forEach {
        AuditLogRecorder.record(
            actorMemberId = actor?.memberId,
            actorRole = actor?.role,
            entityType = AuditEntityType.VOTING_PROXY,
            entityId = it.proxyId,
            action = if (it.create) AuditAction.CREATE else AuditAction.UPDATE,
            after = Json.encodeToString(VotingProxyAuditSnapshot.serializer(), it.snapshot),
        )
    }
}

internal fun recordProxyAdmissionAudit(
    actor: CurrentMember,
    meetingId: Uuid,
    snapshot: ProxyAdmissionAuditSnapshot,
) {
    AuditLogRecorder.record(
        actorMemberId = actor.memberId,
        actorRole = actor.role,
        entityType = AuditEntityType.MEETING,
        entityId = meetingId,
        action = AuditAction.UPDATE,
        after = Json.encodeToString(ProxyAdmissionAuditSnapshot.serializer(), snapshot),
    )
}
