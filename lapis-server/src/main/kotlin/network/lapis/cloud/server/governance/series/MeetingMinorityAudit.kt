package network.lapis.cloud.server.governance.series

import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MinorityRequestAuditKind
import network.lapis.cloud.shared.domain.MinorityRequestAuditSnapshot
import kotlin.uuid.Uuid

/**
 * V1.9.375 -- the audit entries of a minority request ([AuditEntityType.MEETING_MINORITY_REQUEST]). [actor] `null` = the poller. Snapshot: ids,
 * enums and counts only -- never a title, a reason or a name. LAST lock-taking step of the caller's transaction.
 */
internal object MeetingMinorityAudit {
    fun record(
        actor: CurrentMember?,
        snapshot: MinorityRequestAuditSnapshot,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor?.memberId,
            actorRole = actor?.role,
            entityType = AuditEntityType.MEETING_MINORITY_REQUEST,
            entityId = Uuid.parse(snapshot.requestId),
            action = if (snapshot.kind == MinorityRequestAuditKind.CREATED) AuditAction.CREATE else AuditAction.UPDATE,
            after = Json.encodeToString(snapshot),
        )
    }
}
