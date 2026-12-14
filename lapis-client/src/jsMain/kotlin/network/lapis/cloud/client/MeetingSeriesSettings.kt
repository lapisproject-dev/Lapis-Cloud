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
import network.lapis.cloud.shared.rpc.IAuthService
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService

/*
 * V1.9.373 -- the admin switch "Sitzungsreihen planen" (section "Sitzungsreihen" of the page Organisation). Same shape as the other instance
 * switches (`role=switch`, `aria-checked`). Writes ONLY through `updateMeetingSeriesEnabled` (ADMIN). After a change the session is refreshed,
 * because the committee and series pages read `SessionInfoDto.meetingSeriesEnabled` to decide what they offer.
 */

private var meetingSeriesSwitchSerial = 0

internal fun renderMeetingSeriesSettings(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
) {
    lateinit var data: DataSection
    data =
        panel.vPanel(spacing = 6).dataSection<OrganizationSettingsDto>(
            isEmpty = { false },
            load = { guarded { rpcService<IOrganizationSettingsService>().getOrganizationSettings() } },
            render = { body, settings -> renderMeetingSeriesSwitchBody(body, settings.meetingSeriesEnabled, onChanged) },
        )
    data.reload()
}

private fun renderMeetingSeriesSwitchBody(
    panel: SimplePanel,
    initial: Boolean,
    onChanged: () -> Unit,
) {
    val serial = ++meetingSeriesSwitchSerial
    val labelId = "lapis-meeting-series-label-$serial"
    val helpId = "lapis-meeting-series-help-$serial"
    val line = panel.div(className = "lapis-noise-suppression-line")
    val label = line.span(tr("Sitzungsreihen planen"))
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
                "Wenn eingeschaltet, legt der Server für jede aktive Sitzungsreihe die kommenden Sitzungen rechtzeitig an und erinnert an die Ladungsfrist. Ausgeschaltet bleiben bestehende Reihen und Sitzungen unverändert, es werden aber keine neuen Sitzungen angelegt, und Reihen lassen sich nicht ändern. Der Planer selbst läuft nur, wenn er beim Betrieb des Servers freigegeben ist (LAPIS_MEETING_SERIES_POLLER_ENABLED).",
            ),
            className = "text-muted small",
        )
    help.setAttribute("id", helpId)
    switch.onClick {
        val wanted = switch.getAttribute("aria-checked") != "true"
        runGuardedAction(switch) {
            val saved = guarded { rpcService<IOrganizationSettingsService>().updateMeetingSeriesEnabled(wanted) }
            if (saved == null) {
                switch.setAttribute("aria-checked", (!wanted).toString())
            } else {
                switch.setAttribute("aria-checked", saved.meetingSeriesEnabled.toString())
                guarded { rpcService<IAuthService>().getSessionInfo() }?.let { AppState.setSession(it) }
                notifySuccess(
                    if (saved.meetingSeriesEnabled) {
                        gettext(
                            "Die Sitzungsreihen sind eingeschaltet.",
                        )
                    } else {
                        gettext("Die Sitzungsreihen sind ausgeschaltet.")
                    },
                )
                onChanged()
            }
        }
    }
}
