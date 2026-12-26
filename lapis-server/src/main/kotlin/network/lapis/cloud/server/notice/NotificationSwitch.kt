package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

/**
 * V1.9.396 -- the ONLY writer of `organization_settings.decision_notices_enabled` and `appointment_reminders_enabled` (a tripwire test
 * enforces it). Every function runs inside the caller's `transaction {}`. A missing row reads as `false`.
 */
internal object NotificationSwitch {
    fun decisionNoticesEnabled(): Boolean = read(OrganizationSettingsTable.decisionNoticesEnabled)

    fun appointmentRemindersEnabled(): Boolean = read(OrganizationSettingsTable.appointmentRemindersEnabled)

    /** ADMIN only; audited on change, the audit entry is the last lock-taking step. */
    fun setDecisionNoticesInTx(
        enabled: Boolean,
        actor: CurrentMember,
        now: LocalDateTime,
    ) = set(
        column = OrganizationSettingsTable.decisionNoticesEnabled,
        field = "decisionNoticesEnabled",
        enabled = enabled,
        actor = actor,
        now = now,
    )

    fun setAppointmentRemindersInTx(
        enabled: Boolean,
        actor: CurrentMember,
        now: LocalDateTime,
    ) = set(
        column = OrganizationSettingsTable.appointmentRemindersEnabled,
        field = "appointmentRemindersEnabled",
        enabled = enabled,
        actor = actor,
        now = now,
    )

    private fun read(column: Column<Boolean>): Boolean =
        OrganizationSettingsTable
            .select(column)
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.get(column) ?: false

    private fun set(
        column: Column<Boolean>,
        field: String,
        enabled: Boolean,
        actor: CurrentMember,
        now: LocalDateTime,
    ) {
        if (!actor.isAdmin) throw ForbiddenException("Administrator right required")
        val before = read(column)
        if (before == enabled) return
        OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) { it[column] = enabled }
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.ORGANIZATION_SETTINGS,
            entityId = ORGANIZATION_SETTINGS_ID,
            action = AuditAction.UPDATE,
            before = "{\"$field\":$before}",
            after = "{\"$field\":$enabled}",
            occurredAt = now,
        )
    }
}
