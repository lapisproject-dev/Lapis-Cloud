package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h3
import io.kvision.html.p
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.PushAdminStateDto
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService
import network.lapis.cloud.shared.rpc.IPushService

private var pushSwitchSerial = 0

/**
 * V1.9.379 -- the instance switch of the push notifications (ADMIN). Shown only when the operator configured push; writes ONLY through
 * `updatePushEnabled` (audited on change).
 */
internal fun renderOrganizationPushSwitch(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
    load: suspend () -> PushAdminStateDto = { rpcService<IPushService>().getPushAdminState() },
    save: suspend (Boolean) -> Boolean = { rpcService<IOrganizationSettingsService>().updatePushEnabled(it).pushEnabled },
    toastSuccess: (String) -> Unit = { notifySuccess(it) },
) {
    val host = panel.simplePanel()
    AppScope.launch {
        val state = guarded { load() } ?: return@launch
        if (!state.operatorConfigured) return@launch
        val body = host.vPanel(spacing = 6)
        val serial = ++pushSwitchSerial
        val labelId = "lapis-push-switch-label-$serial"
        val helpId = "lapis-push-switch-help-$serial"
        body.h3(tr("Benachrichtigungen")) { addCssClasses("h6 mt-3") }
        val help =
            body.p(
                tr(
                    "Wenn eingeschaltet, können Mitglieder sich auf ihren Geräten über neue Nachrichten benachrichtigen lassen. Die " +
                        "Benachrichtigung enthält weder Absender noch Inhalt. Die Zustellung läuft über den Push-Dienst des " +
                        "Browser-Herstellers, der dabei erfährt, dass und wann ein Gerät benachrichtigt wird.",
                ),
                className = "text-muted small",
            )
        help.setAttribute("id", helpId)
        val line = body.div(className = "lapis-noise-suppression-line")
        val label = line.span(tr("Push-Benachrichtigungen erlauben"))
        label.setAttribute("id", labelId)
        val switch: Button = line.button("", className = "lapis-noise-switch")
        switch.setAttribute("type", "button")
        switch.setAttribute("role", "switch")
        switch.setAttribute("aria-checked", state.enabled.toString())
        switch.setAttribute("aria-labelledby", labelId)
        switch.setAttribute("aria-describedby", helpId)
        switch.onClick {
            val wanted = switch.getAttribute("aria-checked") != "true"
            runGuardedAction(switch) {
                val saved = guarded { save(wanted) }
                if (saved == null) {
                    switch.setAttribute("aria-checked", (!wanted).toString())
                } else {
                    switch.setAttribute("aria-checked", saved.toString())
                    toastSuccess(
                        if (saved) {
                            gettext("Push-Benachrichtigungen sind erlaubt.")
                        } else {
                            gettext("Push-Benachrichtigungen sind ausgeschaltet.")
                        },
                    )
                    onChanged()
                }
            }
        }
    }
}
