package network.lapis.cloud.server.dashboard.sources

import network.lapis.cloud.server.accounting.audit.CashAuditAccess
import network.lapis.cloud.server.dashboard.DashboardSignalSource
import network.lapis.cloud.server.dashboard.SignalContext
import network.lapis.cloud.server.dashboard.signal
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.DashboardModuleKeys
import network.lapis.cloud.shared.domain.DashboardPriority
import network.lapis.cloud.shared.domain.DashboardReasonKeys
import network.lapis.cloud.shared.domain.DashboardSignalDto
import network.lapis.cloud.shared.domain.MemberStatusSets
import kotlin.uuid.Uuid

/**
 * V1.9.400 -- an open audit note of the caller's OWN active grant (one card per year). Reads only the caller's grants (indexed by member);
 * the params are a year and an ISO date, never a name.
 */
internal object CashAuditSignals : DashboardSignalSource {
    override val moduleKey: String = DashboardModuleKeys.CASH_AUDIT

    override fun collect(ctx: SignalContext): List<DashboardSignalDto> {
        if (ctx.role != AccountRole.MEMBER || ctx.status !in MemberStatusSets.ORGANIZATION_MEMBER) return emptyList()
        return CashAuditAccess
            .openSignOffs(memberId = ctx.memberId, today = ctx.today)
            .mapNotNull { grant ->
                signal(
                    module = moduleKey,
                    reason = DashboardReasonKeys.CASH_AUDIT_SIGN_OFF_OPEN,
                    count = 1,
                    priority = DashboardPriority.ACTION,
                    params = mapOf("year" to grant.fiscalYear.toString(), "validUntil" to grant.validUntil.toString()),
                    objectId = Uuid.parse(grant.grantId),
                )
            }
    }
}
