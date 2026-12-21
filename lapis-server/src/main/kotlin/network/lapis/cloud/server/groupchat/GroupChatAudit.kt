package network.lapis.cloud.server.groupchat

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import kotlin.uuid.Uuid

/**
 * V1.9.380 -- the audit entries of the group chats. Snapshots hold ids, enums and counts ONLY, never a group name, a message text or a person's
 * name. Only created, dissolved, role change / ownership transfer, removal, hidden message, resolved report and purge are audited (not joining,
 * leaving, inviting or sending). Must run inside a `transaction {}`; always the LAST lock-taking step of it.
 */
internal object GroupChatAudit {
    fun record(
        actorMemberId: Uuid?,
        groupId: Uuid,
        action: AuditAction,
        snapshot: String,
        now: LocalDateTime,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actorMemberId,
            actorRole = null,
            entityType = AuditEntityType.CHAT_GROUP,
            entityId = groupId,
            action = action,
            after = snapshot,
            occurredAt = now,
        )
    }
}
