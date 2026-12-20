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
import network.lapis.cloud.shared.domain.MeetingInvitationMailSwitchDto
import network.lapis.cloud.shared.rpc.IAuthService
import network.lapis.cloud.shared.rpc.IMeetingInvitationMailService

/*
 * V1.9.376 -- the admin switch "Einladung zu Sitzungen per E-Mail" (section of the page Organisation). Same shape as the other instance switches
 * (`role=switch`, `aria-checked`). Switching ON needs the explicit acknowledgement that the statute allows an invitation by e-mail (checked once;
 * the server keeps it and refuses to switch on without it, too). Writes ONLY through `setMeetingInvitationMailSwitch` (ADMIN); afterwards the
 * session is refreshed because the series form reads `SessionInfoDto.meetingInvitationMailReady` to offer the automatic dispatch.
 */

private var meetingInvitationMailSwitchSerial = 0

internal fun renderMeetingInvitationMailSettings(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
) {
    lateinit var data: DataSection
    data =
        panel.vPanel(spacing = 6).dataSection<MeetingInvitationMailSwitchDto>(
            isEmpty = { false },
            load = { guarded { rpcService<IMeetingInvitationMailService>().getMeetingInvitationMailSwitch() } },
            render = { body, state -> renderMeetingInvitationMailBody(body, state, onChanged) },
        )
    data.reload()
}

private fun renderMeetingInvitationMailBody(
    panel: SimplePanel,
    initial: MeetingInvitationMailSwitchDto,
    onChanged: () -> Unit,
) {
    val serial = ++meetingInvitationMailSwitchSerial
    val labelId = "lapis-meeting-invitation-mail-label-$serial"
    val helpId = "lapis-meeting-invitation-mail-help-$serial"
    var acknowledged = initial.statuteAcknowledged
    val line = panel.div(className = "lapis-noise-suppression-line")
    line.span(tr("Einladung zu Sitzungen per E-Mail")).setAttribute("id", labelId)
    val switch: Button = line.button("", className = "lapis-noise-switch")
    switch.setAttribute("type", "button")
    switch.setAttribute("role", "switch")
    switch.setAttribute("aria-checked", initial.enabled.toString())
    switch.setAttribute("aria-labelledby", labelId)
    switch.setAttribute("aria-describedby", helpId)
    panel
        .p(
            tr(
                "Wenn eingeschaltet, kann die Leitung eines Gremiums die Einladung zu einer Sitzung per E-Mail an die Mitglieder des Gremiums versenden lassen, und Sitzungsreihen können sie automatisch versenden. Der Versand selbst läuft nur, wenn er beim Betrieb des Servers freigegeben ist (LAPIS_MEETING_INVITATION_WORKER_ENABLED).",
            ),
            className = "text-muted small",
        ).setAttribute("id", helpId)
    val ackHost = panel.vPanel(spacing = 4)
    val form = ackHost.lapisForm()
    val ackField =
        form.checkField(
            label = tr("Ich bestätige: Die Satzung erlaubt die Einladung zu Sitzungen per E-Mail."),
            value = false,
        )
    ackHost.visible = !acknowledged
    renderConsentSwitch(
        panel = panel,
        label = tr("Einladungs-Mails nur mit Einwilligung"),
        help =
            tr(
                "Wenn eingeschaltet, erhalten nur Mitglieder eine Einladung per E-Mail, für die eine Einwilligung erfasst ist. " +
                    "Alle anderen laden Sie auf anderem Weg ein.",
            ),
        initial = initial.consentRequired,
        confirmOff =
            tr(
                "Dann erhalten auch Mitglieder ohne Einwilligung Einladungs-Mails. Prüfen Sie, ob Ihre Satzung das zulässt.",
            ),
        write = { rpcService<IMeetingInvitationMailService>().setMeetingInvitationConsentRequired(it).consentRequired },
        onChanged = onChanged,
    )
    renderConsentSwitch(
        panel = panel,
        label = tr("Online erteilte Einwilligungen anerkennen"),
        help =
            tr(
                "Wenn eingeschaltet, können Mitglieder unter „Meine Daten“ selbst einwilligen. Prüfen Sie, ob Ihre Satzung " +
                    "eine schriftliche Einwilligung verlangt.",
            ),
        initial = initial.onlineConsentAccepted,
        confirmOff = null,
        write = { rpcService<IMeetingInvitationMailService>().setMeetingInvitationOnlineConsentAccepted(it).onlineConsentAccepted },
        onChanged = onChanged,
    )
    switch.onClick {
        val wanted = switch.getAttribute("aria-checked") != "true"
        if (wanted && !acknowledged && ackField.value != "true") {
            ackField.showError(tr("Bitte bestätigen Sie zuerst, dass die Satzung die Einladung per E-Mail erlaubt."))
            ackField.focus()
            return@onClick
        }
        runGuardedAction(switch) {
            val saved =
                guarded {
                    rpcService<IMeetingInvitationMailService>().setMeetingInvitationMailSwitch(
                        enabled = wanted,
                        statuteAcknowledged = acknowledged || ackField.value == "true",
                    )
                }
            if (saved == null) {
                switch.setAttribute("aria-checked", (!wanted).toString())
            } else {
                acknowledged = saved.statuteAcknowledged
                ackHost.visible = !acknowledged
                switch.setAttribute("aria-checked", saved.enabled.toString())
                guarded { rpcService<IAuthService>().getSessionInfo() }?.let { AppState.setSession(it) }
                notifySuccess(
                    if (saved.enabled) {
                        gettext("Der Einladungsversand per E-Mail ist eingeschaltet.")
                    } else {
                        gettext("Der Einladungsversand per E-Mail ist ausgeschaltet.")
                    },
                )
                onChanged()
            }
        }
    }
}

/** One consent switch of the section (same shape as the mail switch). Switching OFF asks first when [confirmOff] is given. */
private fun renderConsentSwitch(
    panel: SimplePanel,
    label: String,
    help: String,
    initial: Boolean,
    confirmOff: String?,
    write: suspend (Boolean) -> Boolean,
    onChanged: () -> Unit,
) {
    val serial = ++meetingInvitationMailSwitchSerial
    val labelId = "lapis-invitation-consent-label-$serial"
    val helpId = "lapis-invitation-consent-help-$serial"
    val line = panel.div(className = "lapis-noise-suppression-line")
    line.span(label).setAttribute("id", labelId)
    val switch: Button = line.button("", className = "lapis-noise-switch")
    switch.setAttribute("type", "button")
    switch.setAttribute("role", "switch")
    switch.setAttribute("aria-checked", initial.toString())
    switch.setAttribute("aria-labelledby", labelId)
    switch.setAttribute("aria-describedby", helpId)
    panel.p(help, className = "text-muted small").setAttribute("id", helpId)

    fun save(wanted: Boolean) {
        runGuardedAction(switch) {
            val saved = guarded { write(wanted) }
            if (saved != null) {
                switch.setAttribute("aria-checked", saved.toString())
                notifySuccess(gettext("Die Einstellung wurde gespeichert."))
                onChanged()
            }
        }
    }
    switch.onClick {
        val wanted = switch.getAttribute("aria-checked") != "true"
        if (!wanted && confirmOff != null) {
            confirmDialog(
                title = label,
                message = confirmOff,
                confirmLabel = tr("Ausschalten"),
                focusCancel = true,
            ) { save(false) }
        } else {
            save(wanted)
        }
    }
}
