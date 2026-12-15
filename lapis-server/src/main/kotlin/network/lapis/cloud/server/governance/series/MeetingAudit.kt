package network.lapis.cloud.server.governance.series

import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MeetingAuditKind
import network.lapis.cloud.shared.domain.MeetingAuditSnapshot
import kotlin.uuid.Uuid

/**
 * V1.9.372 -- the audit entries of a Sitzung ([AuditEntityType.MEETING]): created, changed, status changed, invitation record. `entityId` = the
 * meeting id; the snapshot is a [MeetingAuditSnapshot] (ids, enums, dates -- never a title, a place or a name). [actor] `null` = the system
 * itself. Must be the LAST lock-taking step of the caller's transaction ([AuditLogRecorder.record] locks the chain-state row).
 */
internal object MeetingAudit {
    fun record(
        actor: CurrentMember?,
        snapshot: MeetingAuditSnapshot,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor?.memberId,
            actorRole = actor?.role,
            entityType = AuditEntityType.MEETING,
            entityId = Uuid.parse(snapshot.meetingId),
            action =
                when (snapshot.kind) {
                    MeetingAuditKind.CREATED, MeetingAuditKind.REPLACEMENT_CREATED, MeetingAuditKind.MINORITY_CONVENED -> AuditAction.CREATE
                    MeetingAuditKind.AGENDA_ATTACHMENT_ADDED -> AuditAction.CREATE
                    MeetingAuditKind.INVITATION_RECORD_CLEARED, MeetingAuditKind.AGENDA_ATTACHMENT_REMOVED -> AuditAction.VOID
                    MeetingAuditKind.UPDATED,
                    MeetingAuditKind.STATUS_CHANGED,
                    MeetingAuditKind.INVITATION_RECORDED,
                    MeetingAuditKind.INVITATION_REMINDER_SENT,
                    MeetingAuditKind.NEXT_MEETING_APPLIED,
                    MeetingAuditKind.ELECTION_PREP_ADDED,
                    MeetingAuditKind.QUORUM_RELIEF_NOTICE_CONFIRMED,
                    MeetingAuditKind.MOTION_SCHEDULED_URGENT,
                    -> AuditAction.UPDATE
                },
            after = Json.encodeToString(snapshot),
        )
    }
}
