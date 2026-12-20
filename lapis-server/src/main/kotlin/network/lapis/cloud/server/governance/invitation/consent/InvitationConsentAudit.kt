package network.lapis.cloud.server.governance.invitation.consent

import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.InvitationConsentAuditKind
import network.lapis.cloud.shared.domain.InvitationConsentAuditSnapshot
import kotlin.uuid.Uuid

/** V1.9.378 -- `entityId` = the consent id. LAST step of the caller's transaction. */
internal object InvitationConsentAudit {
    fun record(
        actor: CurrentMember,
        snapshot: InvitationConsentAuditSnapshot,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.MEMBER_INVITATION_CONSENT,
            entityId = Uuid.parse(snapshot.consentId),
            action = if (snapshot.kind == InvitationConsentAuditKind.REVOKED) AuditAction.UPDATE else AuditAction.CREATE,
            after = Json.encodeToString(snapshot),
        )
    }
}
