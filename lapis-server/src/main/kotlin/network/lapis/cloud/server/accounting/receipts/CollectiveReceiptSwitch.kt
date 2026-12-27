package network.lapis.cloud.server.accounting.receipts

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
 * V1.9.400 -- the ONLY writer of `organization_settings.collective_receipts_enabled`. Deliberately NOT one of the switches a restore turns off:
 * nothing here sends or issues anything by itself, every run is started by a person.
 */
internal object CollectiveReceiptSwitch {
    fun load(): Boolean =
        OrganizationSettingsTable
            .select(OrganizationSettingsTable.collectiveReceiptsEnabled)
            .where { OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }
            .singleOrNull()
            ?.get(OrganizationSettingsTable.collectiveReceiptsEnabled) ?: false

    /** ADMIN only; audited on a real change. Inside the caller's transaction. */
    fun setInTx(
        enabled: Boolean,
        actor: CurrentMember,
    ) {
        if (!actor.isAdmin) throw ForbiddenException("Administrator right required")
        val before = load()
        if (before == enabled) return
        OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) {
            it[collectiveReceiptsEnabled] = enabled
        }
        AuditLogRecorder.record(
            actorMemberId = actor.memberId,
            actorRole = actor.role,
            entityType = AuditEntityType.ORGANIZATION_SETTINGS,
            entityId = ORGANIZATION_SETTINGS_ID,
            action = AuditAction.UPDATE,
            before = "{\"collectiveReceiptsEnabled\":$before}",
            after = "{\"collectiveReceiptsEnabled\":$enabled}",
        )
    }
}
