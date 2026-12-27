package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import io.kvision.table.cell
import io.kvision.table.row
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.CashAuditGrantDto
import network.lapis.cloud.shared.domain.CashAuditGrantInput
import network.lapis.cloud.shared.domain.CashAuditGrantStatus
import network.lapis.cloud.shared.domain.CashAuditRevokeInput
import network.lapis.cloud.shared.domain.CashAuditRules
import network.lapis.cloud.shared.domain.MemberSelectionDto
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ICashAuditService
import network.lapis.cloud.shared.rpc.IMemberService

/** V1.9.400 -- the board's tab "Kassenprüfung": who may audit which year, grant and revoke. */
internal fun renderCashAuditGrantsTab(panel: SimplePanel) {
    val root = panel.vPanel(spacing = 8)
    root.p(
        tr(
            "Ein Kassenprüfer sieht die Finanzen eines Geschäftsjahres nur lesend und für begrenzte Zeit. Er erhält dadurch kein " +
                "Amt. API-Schlüssel und KI-Agenten (MCP) haben keinen Zugriff auf die Kassenprüfung.",
        ),
    ) { addCssClasses("text-muted small") }
    val formHost = root.vPanel(spacing = 6)
    lateinit var data: DataSection
    data =
        root.dataSection<List<CashAuditGrantDto>>(
            emptyText = gettext("Es gibt noch keinen Zugang zur Kassenprüfung."),
            isEmpty = { it.isEmpty() },
            load = { guarded { rpcService<ICashAuditService>().listCashAuditGrants() } },
            render = { body, grants -> renderGrantTable(body, grants) { data.reload() } },
        )
    data.reload()
    renderGrantForm(formHost) { data.reload() }
}

private fun renderGrantTable(
    panel: SimplePanel,
    grants: List<CashAuditGrantDto>,
    onChanged: () -> Unit,
) {
    val table =
        panel.masterTable(
            tr("Zugänge zur Kassenprüfung"),
            listOf(
                TableHeader(tr("Mitglied")),
                TableHeader(tr("Geschäftsjahr")),
                TableHeader(tr("Gültig bis")),
                TableHeader(tr("Stand")),
                TableHeader(tr("Prüfvermerk")),
                TableHeader(""),
            ),
        )
    grants.forEach { grant ->
        table.row {
            textCell(grant.memberDisplayName)
            textCell(grant.fiscalYear.toString())
            textCell(trusted(formatDate(grant.validUntil)))
            cell { statusBadge(cashAuditStatusLabel(grant.status), cashAuditStatusColor(grant.status)) }
            cell {
                val verdict = grant.signOffVerdict
                val at = grant.signedOffAt
                if (verdict != null && at != null) {
                    div(gettext("%1 am %2", cashAuditVerdictLabel(verdict), formatDate(toOrganizationZone(at).date)))
                    grant.signOffNote?.let { untrustedDiv(it, className = "text-muted small") }
                }
            }
            cell {
                if (grant.status == CashAuditGrantStatus.ACTIVE || grant.status == CashAuditGrantStatus.NOT_YET_VALID) {
                    val revoke = actionButton(ActionIcon.REVOKE, tr("Zugang widerrufen"), ButtonStyle.OUTLINEDANGER, small = true)
                    revoke.onClick {
                        confirmWithReasonDialog(
                            title = tr("Zugang widerrufen?"),
                            message = tr("Der Zugriff endet sofort. Ein abgegebener Prüfvermerk bleibt erhalten."),
                            reasonLabel = tr("Begründung"),
                            reasonRequired = true,
                            reasonMaxLength = CashAuditRules.REASON_MAX_LENGTH,
                            confirmLabel = tr("Zugang widerrufen"),
                            confirmIcon = ActionIcon.REVOKE,
                        ) { reason ->
                            runGuardedAction(revoke) {
                                val result =
                                    guarded {
                                        rpcService<ICashAuditService>()
                                            .revokeCashAudit(
                                                CashAuditRevokeInput(
                                                    grantId = grant.id,
                                                    version = grant.version,
                                                    reason = reason.orEmpty(),
                                                ),
                                            )
                                    }
                                if (result != null) {
                                    notifySuccess(gettext("Der Zugang ist widerrufen."))
                                    onChanged()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun renderGrantForm(
    host: SimplePanel,
    onGranted: () -> Unit,
) {
    AppScope.launch {
        val members: List<MemberSelectionDto> =
            guarded { rpcService<IMemberService>().listMembersForSelection() }?.filter { it.status == MemberStatus.ACTIVE }
                ?: return@launch
        host.h2(tr("Zugang erteilen")) { addCssClass("h5") }
        val form = host.lapisForm()
        val member =
            form.searchableSelectField(
                label = tr("Mitglied"),
                options = members.map { it.id to sanitizeUntrustedI18nText(it.displayName) },
                required = true,
                requiredMessage = gettext("Bitte ein Mitglied auswählen."),
            )
        val thisYear = organizationToday().year
        val year =
            form.selectField(
                label = tr("Geschäftsjahr"),
                options = (thisYear downTo thisYear - 10).map { it.toString() to it.toString() },
                value = (thisYear - 1).toString(),
                required = true,
            )
        form.panel.p(tr("Gültig ab: heute")) { addCssClasses("text-muted small") }
        val until =
            form.localDateField(
                label = tr("Gültig bis"),
                value = CashAuditRules.suggestedValidUntil(fiscalYear = thisYear - 1, today = organizationToday()),
                required = true,
                extraHint = gettext("Höchstens zwölf Monate."),
            )
        val grantButton = newActionButton(ActionIcon.ADD, tr("Zugang erteilen"), ButtonStyle.PRIMARY)
        form.buttons(primary = grantButton)
        grantButton.onClick {
            form.submit(grantButton) {
                val date = until.localDateOrNull() ?: return@submit
                val input = CashAuditGrantInput(memberId = member.value, fiscalYear = year.value.toInt(), validUntil = date)
                form.submitRefusable(button = grantButton, fieldFor = { until }) {
                    rpcService<ICashAuditService>().grantCashAudit(input)
                    notifySuccess(gettext("Der Zugang ist erteilt."))
                    onGranted()
                }
            }
        }
    }
}
