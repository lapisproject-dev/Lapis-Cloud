package network.lapis.cloud.server.groupchat

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

/**
 * V1.9.380 -- the ONLY writer of `organization_settings.group_chat_enabled` (a tripwire test enforces it). Every function must run inside the
 * caller's `transaction {}`. A missing row reads as `false`: the switch fails closed.
 */
internal object GroupChatSwitch {
    fun load(): Boolean =
        OrganizationSettingsTable
            .select(OrganizationSettingsTable.groupChatEnabled)
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.get(OrganizationSettingsTable.groupChatEnabled) ?: false

    /** ADMIN only. Returns whether the value changed; the audit entry (only then) is the last lock-taking step. */
    fun setInTx(
        enabled: Boolean,
        actor: CurrentMember,
        now: LocalDateTime,
    ): Boolean {
        if (!actor.isAdmin) throw ForbiddenException("Administrator right required")
        val before = load()
        if (before == enabled) return false
        OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) { it[groupChatEnabled] = enabled }
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.ORGANIZATION_SETTINGS,
            entityId = ORGANIZATION_SETTINGS_ID,
            action = AuditAction.UPDATE,
            before = "{\"groupChatEnabled\":$before}",
            after = "{\"groupChatEnabled\":$enabled}",
            occurredAt = now,
        )
        return true
    }
}
