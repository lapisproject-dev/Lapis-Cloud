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

/*
 * V1.9.344 -- the admin switch "Automatische Übersetzung öffentlicher Veranstaltungen erlauben" (section "Allgemein" of the page Organisation).
 * Same shape as the other instance switches (`role=switch`, `aria-checked`, saves at once). Writes ONLY through `updateTranslationEnabled`
 * (ADMIN, audited on change). The notice stands BEFORE the switch: what is sent, to whom, and what the author still has to agree to.
 */

private var translationSwitchSerial = 0

/** Reads the current value itself (own data section) and renders the notice and the switch; [onChanged] lets the page refresh its summary line. */
internal fun renderOrganizationTranslationSwitch(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
) {
    lateinit var data: DataSection
    data =
        panel.vPanel(spacing = 6).dataSection<OrganizationSettingsDto>(
            isEmpty = { false },
            load = { guarded { rpcService<IOrganizationSettingsService>().getOrganizationSettings() } },
            render = { body, settings -> renderOrganizationTranslationSwitchBody(body, settings, onChanged) },
        )
    data.reload()
}

private fun renderOrganizationTranslationSwitchBody(
    panel: SimplePanel,
    initial: OrganizationSettingsDto,
    onChanged: () -> Unit,
) {
    val serial = ++translationSwitchSerial
    val labelId = "lapis-translation-switch-label-$serial"
    val helpId = "lapis-translation-switch-help-$serial"
    val help =
        panel.p(
            tr(
                "Wenn eingeschaltet, kann der Autor einer öffentlichen Veranstaltung erlauben, dass deren öffentlicher Text (Titel, Kurztext, Beschreibung, Bildbeschreibung) beim Aufruf in einer anderen Sprache maschinell übersetzt wird. Dazu wird der Text an den vom Betreiber eingerichteten Übersetzungsdienst gesendet (Auftragsverarbeitung nach Art. 28 DSGVO). Übersetzte Texte sind als maschinell übersetzt (KI) gekennzeichnet (Art. 50 KI-Verordnung). Ohne die Einwilligung des Autors wird nichts gesendet; Ort, Preis, Datum und Links nie. Ausschalten stoppt die Übermittlung sofort; gespeicherte Übersetzungen werden nach spätestens etwa 90 Sekunden nicht mehr angezeigt.",
            ),
            className = "text-muted small",
        )
    help.setAttribute("id", helpId)
    val line = panel.div(className = "lapis-noise-suppression-line")
    val label = line.span(tr("Automatische Übersetzung öffentlicher Veranstaltungen erlauben"))
    label.setAttribute("id", labelId)
    val switch: Button = line.button("", className = "lapis-noise-switch")
    switch.setAttribute("type", "button")
    switch.setAttribute("role", "switch")
    switch.setAttribute("aria-checked", initial.translationEnabled.toString())
    switch.setAttribute("aria-labelledby", labelId)
    switch.setAttribute("aria-describedby", helpId)
    if (!initial.translationOperatorReady) {
        panel.p(
            tr("Der Betreiber hat keinen Übersetzungsdienst eingerichtet. Die Einstellung wirkt erst danach."),
            className = "text-warning small",
        )
    }
    switch.onClick {
        val wanted = switch.getAttribute("aria-checked") != "true"
        runGuardedAction(switch) {
            val saved = guarded { rpcService<IOrganizationSettingsService>().updateTranslationEnabled(wanted) }
            if (saved == null) {
                switch.setAttribute("aria-checked", (!wanted).toString())
            } else {
                switch.setAttribute("aria-checked", saved.translationEnabled.toString())
                notifySuccess(
                    if (saved.translationEnabled) {
                        gettext("Die automatische Übersetzung öffentlicher Veranstaltungen ist erlaubt.")
                    } else {
                        gettext("Die automatische Übersetzung öffentlicher Veranstaltungen ist ausgeschaltet.")
                    },
                )
                onChanged()
            }
        }
    }
}
