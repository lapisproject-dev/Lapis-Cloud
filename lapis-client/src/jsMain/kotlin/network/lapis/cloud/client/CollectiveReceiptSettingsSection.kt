package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.p
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService

private var collectiveSwitchSerial = 0

/** V1.9.400 -- the switch of the annual collective receipts on the organisation page (ADMIN). */
internal fun renderCollectiveReceiptSettings(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
) {
    lateinit var data: DataSection
    data =
        panel.vPanel(spacing = 6).dataSection<OrganizationSettingsDto>(
            isEmpty = { false },
            load = { guarded { rpcService<IOrganizationSettingsService>().getOrganizationSettings() } },
            render = { body, settings -> renderCollectiveSwitch(body, settings.collectiveReceiptsEnabled, onChanged) },
        )
    data.reload()
}

private fun renderCollectiveSwitch(
    panel: SimplePanel,
    initial: Boolean,
    onChanged: () -> Unit,
) {
    val serial = ++collectiveSwitchSerial
    val labelId = "lapis-collective-label-$serial"
    val helpId = "lapis-collective-help-$serial"
    val line = panel.div(className = "lapis-noise-suppression-line")
    val label = line.span(tr("Sammelbestätigungen erstellen"))
    label.setAttribute("id", labelId)
    val switch: Button = line.button("", className = "lapis-noise-switch")
    switch.setAttribute("type", "button")
    switch.setAttribute("role", "switch")
    switch.setAttribute("aria-checked", initial.toString())
    switch.setAttribute("aria-labelledby", labelId)
    switch.setAttribute("aria-describedby", helpId)
    val help =
        panel.p(
            tr(
                "Der Wortlaut der Sammelbestätigung ist nicht steuerberaterlich geprüft. Bitte lassen Sie ihn prüfen, bevor Sie " +
                    "die Funktion einschalten.",
            ),
            className = "text-muted small",
        )
    help.setAttribute("id", helpId)
    switch.onClick {
        val wanted = switch.getAttribute("aria-checked") != "true"
        runGuardedAction(switch) {
            val saved = guarded { rpcService<IOrganizationSettingsService>().updateCollectiveReceiptsEnabled(wanted) }
            if (saved != null) {
                switch.setAttribute("aria-checked", saved.collectiveReceiptsEnabled.toString())
                notifySuccess(
                    if (saved.collectiveReceiptsEnabled) {
                        gettext("Die Sammelbestätigungen sind eingeschaltet.")
                    } else {
                        gettext("Die Sammelbestätigungen sind ausgeschaltet.")
                    },
                )
                onChanged()
            }
        }
    }
}
