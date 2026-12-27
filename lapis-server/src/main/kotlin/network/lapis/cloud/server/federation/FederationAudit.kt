package network.lapis.cloud.server.federation

import kotlinx.serialization.json.JsonObject
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import kotlin.uuid.Uuid

/**
 * V1.9.403 -- one audit entry of a federation / trust anchor action, inside the caller's transaction. [after] carries only ids, states,
 * directions, key ids, normalised URIs and the step-up purpose -- NEVER a PEM or any key material.
 */
internal fun recordFederationAudit(
    actor: CurrentMember,
    entityType: AuditEntityType,
    entityId: Uuid,
    action: AuditAction,
    after: JsonObject,
) {
    AuditLogRecorder.record(
        actorMemberId = actor.memberId,
        actorRole = actor.role,
        entityType = entityType,
        entityId = entityId,
        action = action,
        after = after.toString(),
    )
}
