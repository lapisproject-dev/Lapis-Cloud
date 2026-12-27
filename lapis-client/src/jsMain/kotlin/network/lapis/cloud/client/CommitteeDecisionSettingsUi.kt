package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.form.check.CheckBox
import io.kvision.html.ButtonStyle
import io.kvision.html.h2
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import network.lapis.cloud.shared.domain.CommitteeDecisionSettingsInput
import network.lapis.cloud.shared.domain.CommitteeDto
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.rpc.IGovernanceService

/** V1.9.402 -- "Entscheidungswege" of a committee (BOARD/ADMIN): the sub-fields are hidden while their switch is off. */
internal fun renderCommitteeDecisionSettings(
    panel: SimplePanel,
    committee: CommitteeDto,
    onSaved: () -> Unit,
) {
    panel.h2(tr("Entscheidungswege")) { addCssClass("h5") }
    panel.p(tr("Ob dieses Verfahren zulässig ist, richtet sich nach der Satzung und dem Gesetz.")) {
        addCssClasses("text-muted small mb-0")
    }
    val form = panel.lapisForm()
    val proxy = form.checkField(label = tr("Stimmrechtsübertragung"), value = committee.proxyEnabled)
    val proxyFields = form.panel.vPanel(spacing = 6)
    val max =
        form.textField(
            label = tr("Höchstzahl je Person"),
            value = committee.proxyMaxPerHolder.toString(),
            required = true,
            host = proxyFields,
            hint = gettext("%1 bis %2.", 1, 10),
            rule = { FormRules.intInRange(value = it, min = 1, max = 10) },
        )
    val admission =
        form.selectField(
            label = tr("Zulassung"),
            options =
                listOf(
                    ProxyAdmissionMode.PER_MEETING.name to gettext("Je Sitzung durch Beschluss"),
                    ProxyAdmissionMode.ALL_MEETINGS.name to gettext("Für alle Sitzungen"),
                ),
            value = committee.proxyAdmission.name,
            host = proxyFields,
        )
    proxyFields.add(
        io.kvision.html.Div(tr("Bei geheimen Wahlen und im Umlaufbeschluss gibt es keine Stimmrechtsübertragung.")) {
            addCssClasses("text-muted small")
        },
    )
    val written = form.checkField(label = tr("Umlaufbeschluss"), value = committee.writtenResolutionEnabled)
    val writtenFields = form.panel.vPanel(spacing = 6)
    val rule =
        form.selectField(
            label = tr("Standardregel"),
            options = WrittenResolutionRule.entries.map { it.name to writtenRuleLabel(it) },
            value = committee.writtenResolutionDefaultRule.name,
            host = writtenFields,
        )
    val majorityHost = writtenFields.vPanel()
    val majority =
        form.selectField(
            label = tr("Mehrheit"),
            options = WrittenResolutionMajority.entries.map { it.name to writtenMajorityLabel(it) },
            value = (committee.writtenResolutionDefaultMajority ?: WrittenResolutionMajority.SIMPLE).name,
            host = majorityHost,
        )

    fun update() {
        proxyFields.visible = (proxy.control as CheckBox).value
        writtenFields.visible = (written.control as CheckBox).value
        majorityHost.visible = rule.value == WrittenResolutionRule.ALL_VOTE_MAJORITY.name
    }
    (proxy.control as CheckBox).subscribe { update() }
    (written.control as CheckBox).subscribe { update() }
    rule.subscribe { update() }
    update()

    val save = newActionButton(ActionIcon.SAVE, tr("Entscheidungswege speichern"), ButtonStyle.PRIMARY)
    form.buttons(primary = save)
    save.onClick {
        form.submit(save) {
            val selectedRule = parseOptionalEnum<WrittenResolutionRule>(rule.value) ?: return@submit
            val input =
                CommitteeDecisionSettingsInput(
                    proxyEnabled = (proxy.control as CheckBox).value,
                    proxyMaxPerHolder = max.value.trim().toIntOrNull() ?: committee.proxyMaxPerHolder,
                    proxyAdmission = parseOptionalEnum<ProxyAdmissionMode>(admission.value) ?: committee.proxyAdmission,
                    writtenResolutionEnabled = (written.control as CheckBox).value,
                    writtenResolutionDefaultRule = selectedRule,
                    writtenResolutionDefaultMajority =
                        if (selectedRule == WrittenResolutionRule.ALL_VOTE_MAJORITY) {
                            parseOptionalEnum<WrittenResolutionMajority>(majority.value)
                        } else {
                            null
                        },
                )
            if (guarded { rpcService<IGovernanceService>().setCommitteeDecisionSettings(committee.id, input) } != null) {
                notifySuccess(tr("Die Entscheidungswege wurden gespeichert."))
                onSaved()
            }
        }
    }
}
