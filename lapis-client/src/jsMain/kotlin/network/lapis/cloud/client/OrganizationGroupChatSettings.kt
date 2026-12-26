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
import io.kvision.panel.simplePanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService

private var groupChatSwitchSerial = 0

/**
 * V1.9.382 -- the instance switch of the group chats (ADMIN, off by default). Writes ONLY through `updateGroupChatEnabled`; switching off hides
 * the groups for everybody at once (the data stays and returns when the switch is turned on again). A switch-off first asks once.
 */
internal fun renderOrganizationGroupChatSwitch(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
    initial: suspend () -> Boolean = { rpcService<IOrganizationSettingsService>().getOrganizationSettings().groupChatEnabled },
    save: suspend (Boolean) -> Boolean = { rpcService<IOrganizationSettingsService>().updateGroupChatEnabled(it).groupChatEnabled },
    toastSuccess: (String) -> Unit = { notifySuccess(it) },
) {
    val host = panel.simplePanel()
    AppScope.launch {
        val enabled = guarded { initial() } ?: return@launch
        val body = host.vPanel(spacing = 6)
        val serial = ++groupChatSwitchSerial
        val labelId = "lapis-group-chat-switch-label-$serial"
        val helpId = "lapis-group-chat-switch-help-$serial"
        val help =
            body.p(
                tr(
                    "Wenn eingeschaltet, können Mitglieder Gruppenchats anlegen und einander dazu einladen. Wenn ausgeschaltet, sind die " +
                        "Gruppenchats für alle ausgeblendet; die Inhalte bleiben erhalten und erscheinen beim erneuten Einschalten wieder.",
                ),
                className = "text-muted small",
            )
        help.setAttribute("id", helpId)
        val line = body.div(className = "lapis-noise-suppression-line")
        line.span(tr("Gruppenchats erlauben")).setAttribute("id", labelId)
        val switch: Button = line.button("", className = "lapis-noise-switch")
        switch.setAttribute("type", "button")
        switch.setAttribute("role", "switch")
        switch.setAttribute("aria-checked", enabled.toString())
        switch.setAttribute("aria-labelledby", labelId)
        switch.setAttribute("aria-describedby", helpId)
        val confirmHost = body.simplePanel()

        fun apply(wanted: Boolean) {
            confirmHost.removeAll()
            runGuardedAction(switch) {
                val saved = guarded { save(wanted) }
                if (saved == null) {
                    switch.setAttribute("aria-checked", (!wanted).toString())
                } else {
                    switch.setAttribute("aria-checked", saved.toString())
                    toastSuccess(if (saved) gettext("Gruppenchats sind erlaubt.") else gettext("Gruppenchats sind ausgeschaltet."))
                    onChanged()
                }
            }
        }
        switch.onClick {
            val wanted = switch.getAttribute("aria-checked") != "true"
            if (wanted) {
                apply(true)
            } else {
                confirmHost.removeAll()
                confirmHost.inlineConfirm(
                    question = tr("Die Gruppenchats werden für alle ausgeblendet. Die Inhalte bleiben erhalten. Fortfahren?"),
                    confirmLabel = tr("Ausschalten"),
                    icon = ActionIcon.CANCEL,
                    onCancel = { confirmHost.removeAll() },
                    onConfirm = { apply(false) },
                )
            }
        }
    }
}

private var noticeSwitchSerial = 0

/**
 * V1.9.396 -- the two instance switches of the notices (ADMIN, off by default): opened decisions, and reminders of meetings, events and
 * shifts. Writes only through the two dedicated methods; the server refuses to switch on without a working mail delivery.
 */
internal fun renderOrganizationNoticeSwitches(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
    initial: suspend () -> OrganizationSettingsDto = { rpcService<IOrganizationSettingsService>().getOrganizationSettings() },
    saveDecisions: suspend (Boolean) -> Boolean = {
        rpcService<IOrganizationSettingsService>().updateDecisionNoticesEnabled(it).decisionNoticesEnabled
    },
    saveAppointments: suspend (Boolean) -> Boolean = {
        rpcService<IOrganizationSettingsService>().updateAppointmentRemindersEnabled(it).appointmentRemindersEnabled
    },
) {
    val host = panel.simplePanel()
    AppScope.launch {
        val settings = guarded { initial() } ?: return@launch
        val body = host.vPanel(spacing = 6)
        noticeSwitch(
            body = body,
            label = tr("Entscheidungen ankündigen"),
            help =
                tr(
                    "Wenn eingeschaltet, erhalten Stimmberechtigte eine E-Mail und eine Push-Benachrichtigung, wenn eine Abstimmung, " +
                        "Wahl oder Konsensierung beginnt, und eine Erinnerung vor Ablauf der Frist.",
                ),
            enabled = settings.decisionNoticesEnabled,
            save = saveDecisions,
            onChanged = onChanged,
        )
        noticeSwitch(
            body = body,
            label = tr("An Termine erinnern"),
            help =
                tr(
                    "Wenn eingeschaltet, erinnert das System am Vortag an Sitzungen, Veranstaltungen und Helferschichten. " +
                        "Gäste von Veranstaltungen erhalten eine E-Mail.",
                ),
            enabled = settings.appointmentRemindersEnabled,
            save = saveAppointments,
            onChanged = onChanged,
        )
    }
}

private fun noticeSwitch(
    body: SimplePanel,
    label: String,
    help: String,
    enabled: Boolean,
    save: suspend (Boolean) -> Boolean,
    onChanged: () -> Unit,
) {
    val serial = ++noticeSwitchSerial
    val labelId = "lapis-notice-switch-label-$serial"
    val helpId = "lapis-notice-switch-help-$serial"
    body.p(help, className = "text-muted small mb-1").setAttribute("id", helpId)
    val line = body.div(className = "lapis-noise-suppression-line")
    line.span(label).setAttribute("id", labelId)
    val switch: Button = line.button("", className = "lapis-noise-switch")
    switch.setAttribute("type", "button")
    switch.setAttribute("role", "switch")
    switch.setAttribute("aria-checked", enabled.toString())
    switch.setAttribute("aria-labelledby", labelId)
    switch.setAttribute("aria-describedby", helpId)
    switch.onClick {
        val wanted = switch.getAttribute("aria-checked") != "true"
        runGuardedAction(switch) {
            val saved = guarded { save(wanted) }
            if (saved != null) {
                switch.setAttribute("aria-checked", saved.toString())
                notifySuccess(gettext("Gespeichert"))
                onChanged()
            }
        }
    }
}
