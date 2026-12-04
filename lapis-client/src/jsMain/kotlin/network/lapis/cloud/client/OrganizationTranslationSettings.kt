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
    translationSwitchHandler(
        switch = switch,
        save = { wanted -> guarded { rpcService<IOrganizationSettingsService>().updateTranslationEnabled(wanted) } },
        isOn = { it.translationEnabled },
        onMessage = { gettext("Die automatische Übersetzung öffentlicher Veranstaltungen ist erlaubt.") },
        offMessage = { gettext("Die automatische Übersetzung öffentlicher Veranstaltungen ist ausgeschaltet.") },
        onChanged = onChanged,
    )
    renderCarpoolTranslationSwitch(panel = panel, initial = initial, onChanged = onChanged)
    renderAuctionTranslationSwitch(panel = panel, initial = initial, onChanged = onChanged)
}

/**
 * V1.9.347 (T6) -- the second switch: the translation of the free-text note of carpool trips (members only). Effective only together with the
 * main switch above (fail closed on the server). Writes ONLY through `updateCarpoolTranslationEnabled` (ADMIN, audited on change).
 */
private fun renderCarpoolTranslationSwitch(
    panel: SimplePanel,
    initial: OrganizationSettingsDto,
    onChanged: () -> Unit,
) {
    val serial = ++translationSwitchSerial
    val labelId = "lapis-carpool-translation-switch-label-$serial"
    val helpId = "lapis-carpool-translation-switch-help-$serial"
    val help =
        panel.p(
            tr(
                "Wenn eingeschaltet, kann der Autor einer Fahrt in der Mitfahrzentrale erlauben, dass seine Notiz für Mitglieder, die eine andere Sprache nutzen, maschinell übersetzt wird. Dazu wird nur der Text der Notiz an den vom Betreiber eingerichteten Übersetzungsdienst gesendet (Auftragsverarbeitung nach Art. 28 DSGVO); Orte, Uhrzeiten, Treffpunkt, Kontaktdaten und der Name des Autors nie. Übersetzte Notizen sind als maschinell übersetzt (KI) gekennzeichnet (Art. 50 KI-Verordnung) und nur für Mitglieder sichtbar. Der Schalter wirkt nur, solange auch die Übersetzung öffentlicher Veranstaltungen eingeschaltet ist. Ausschalten stoppt die Übermittlung sofort; gespeicherte Übersetzungen werden nicht mehr angezeigt.",
            ),
            className = "text-muted small",
        )
    help.setAttribute("id", helpId)
    val line = panel.div(className = "lapis-noise-suppression-line")
    val label = line.span(tr("Automatische Übersetzung der Notizen in der Mitfahrzentrale erlauben"))
    label.setAttribute("id", labelId)
    val switch: Button = line.button("", className = "lapis-noise-switch")
    switch.setAttribute("type", "button")
    switch.setAttribute("role", "switch")
    switch.setAttribute("aria-checked", initial.carpoolTranslationEnabled.toString())
    switch.setAttribute("aria-labelledby", labelId)
    switch.setAttribute("aria-describedby", helpId)
    translationSwitchHandler(
        switch = switch,
        save = { wanted -> guarded { rpcService<IOrganizationSettingsService>().updateCarpoolTranslationEnabled(wanted) } },
        isOn = { it.carpoolTranslationEnabled },
        onMessage = { gettext("Die automatische Übersetzung der Notizen in der Mitfahrzentrale ist erlaubt.") },
        offMessage = { gettext("Die automatische Übersetzung der Notizen in der Mitfahrzentrale ist ausgeschaltet.") },
        onChanged = onChanged,
    )
}

/**
 * V1.9.348 (T5b) -- the third switch: the translation of the title and description of auctions (members only). Effective only together with the
 * main switch (fail closed on the server). Writes ONLY through `updateAuctionTranslationEnabled` (ADMIN, audited on change).
 */
private fun renderAuctionTranslationSwitch(
    panel: SimplePanel,
    initial: OrganizationSettingsDto,
    onChanged: () -> Unit,
) {
    val serial = ++translationSwitchSerial
    val labelId = "lapis-auction-translation-switch-label-$serial"
    val helpId = "lapis-auction-translation-switch-help-$serial"
    val help =
        panel.p(
            tr(
                "Wenn eingeschaltet, kann der Verkäufer einer Auktion erlauben, dass Titel und Beschreibung für Mitglieder, die eine andere Sprache nutzen, maschinell übersetzt werden. Dazu werden nur diese beiden Texte an den vom Betreiber eingerichteten Übersetzungsdienst gesendet (Auftragsverarbeitung nach Art. 28 DSGVO); Preise, Währung, Endzeit, Name und Zahlungsdaten nie. Übersetzte Texte sind als maschinell übersetzt (KI) gekennzeichnet (Art. 50 KI-Verordnung), das Original bleibt maßgeblich, und sie sind nur für Mitglieder sichtbar. Der Schalter wirkt nur, solange auch die Übersetzung öffentlicher Veranstaltungen eingeschaltet ist. Ausschalten stoppt die Übermittlung sofort; gespeicherte Übersetzungen werden nicht mehr angezeigt. Titel aus Auktionshinweisen von Partnerservern werden dann ebenfalls übersetzt, und eigene Auktionen mit Zustimmung des Verkäufers werden Partnerservern als übersetzbar gemeldet.",
            ),
            className = "text-muted small",
        )
    help.setAttribute("id", helpId)
    val line = panel.div(className = "lapis-noise-suppression-line")
    val label = line.span(tr("Auktionen automatisch übersetzen"))
    label.setAttribute("id", labelId)
    val switch: Button = line.button("", className = "lapis-noise-switch")
    switch.setAttribute("type", "button")
    switch.setAttribute("role", "switch")
    switch.setAttribute("aria-checked", initial.auctionTranslationEnabled.toString())
    switch.setAttribute("aria-labelledby", labelId)
    switch.setAttribute("aria-describedby", helpId)
    translationSwitchHandler(
        switch = switch,
        save = { wanted -> guarded { rpcService<IOrganizationSettingsService>().updateAuctionTranslationEnabled(wanted) } },
        isOn = { it.auctionTranslationEnabled },
        onMessage = { gettext("Die automatische Übersetzung der Auktionen ist erlaubt.") },
        offMessage = { gettext("Die automatische Übersetzung der Auktionen ist ausgeschaltet.") },
        onChanged = onChanged,
    )
}

/** The shared click handler of both switches: save at once, show the answer of the server, tell the page. */
private fun translationSwitchHandler(
    switch: Button,
    save: suspend (Boolean) -> OrganizationSettingsDto?,
    isOn: (OrganizationSettingsDto) -> Boolean,
    onMessage: () -> String,
    offMessage: () -> String,
    onChanged: () -> Unit,
) {
    switch.onClick {
        val wanted = switch.getAttribute("aria-checked") != "true"
        runGuardedAction(switch) {
            val saved = save(wanted)
            if (saved == null) {
                switch.setAttribute("aria-checked", (!wanted).toString())
            } else {
                switch.setAttribute("aria-checked", isOn(saved).toString())
                notifySuccess(if (isOn(saved)) onMessage() else offMessage())
                onChanged()
            }
        }
    }
}
