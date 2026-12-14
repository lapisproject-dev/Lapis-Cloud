package network.lapis.cloud.server.governance.series

import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingSeriesAuditKind
import network.lapis.cloud.shared.domain.MeetingSeriesAuditSnapshot
import kotlin.uuid.Uuid

/**
 * V1.9.372 -- the audit entries of a meeting series ([AuditEntityType.MEETING_SERIES]). [actor] `null` = the planner. Snapshot: ids, enums,
 * dates and numbers only -- never a title, a place or a name. LAST lock-taking step of the caller's transaction.
 */
internal object MeetingSeriesAudit {
    fun record(
        actor: CurrentMember?,
        snapshot: MeetingSeriesAuditSnapshot,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor?.memberId,
            actorRole = actor?.role,
            entityType = AuditEntityType.MEETING_SERIES,
            entityId = Uuid.parse(snapshot.seriesId),
            action =
                when (snapshot.kind) {
                    MeetingSeriesAuditKind.CREATED, MeetingSeriesAuditKind.MEETING_CREATED_BY_SYSTEM -> AuditAction.CREATE
                    MeetingSeriesAuditKind.DELETED -> AuditAction.VOID
                    MeetingSeriesAuditKind.UPDATED,
                    MeetingSeriesAuditKind.PAUSED,
                    MeetingSeriesAuditKind.RESUMED,
                    MeetingSeriesAuditKind.ENDED,
                    MeetingSeriesAuditKind.TEMPLATE_UPDATED,
                    -> AuditAction.UPDATE
                },
            after = Json.encodeToString(snapshot),
        )
    }
}
