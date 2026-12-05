package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import network.lapis.cloud.shared.domain.CountryCodes
import network.lapis.cloud.shared.domain.OrganizationSettingsDto
import network.lapis.cloud.shared.rpc.IOrganizationSettingsService

/*
 * V1.9.357 -- the ADMIN setting "Land der Organisation" (section "Allgemein" of the page Organisation). A public self-declaration sent to partner
 * servers. Saved through its own RPC (`updateOrganizationCountryCode`). NOTHING is preselected or derived from the postal address: only an
 * explicitly stored code is shown, otherwise "Keine Angabe".
 */

/** The stored code if it is a selectable one, else `""` ("Keine Angabe"). Never derived from any other field. */
internal fun organizationCountryValue(settings: OrganizationSettingsDto): String = CountryCodes.strictCodeOrNull(settings.countryCode) ?: ""

/** Renders the setting into [panel]; [onChanged] lets the page refresh its summary line. */
internal fun renderOrganizationCountrySettings(
    panel: SimplePanel,
    onChanged: () -> Unit = {},
) {
    panel.p(
        tr(
            "Wird an Partnerserver übermittelt und dort mit Ländername und Flagge angezeigt. Wird nicht aus der Postanschrift übernommen.",
        ),
        className = "text-muted small",
    )
    panel
        .vPanel(spacing = 6)
        .dataSection<OrganizationSettingsDto>(
            isEmpty = { false },
            load = { guarded { rpcService<IOrganizationSettingsService>().getOrganizationSettings() } },
            render = { body, settings -> renderCountryForm(body, organizationCountryValue(settings), onChanged) },
        ).reload()
}

private fun renderCountryForm(
    panel: SimplePanel,
    initial: String,
    onChanged: () -> Unit,
) {
    var saved = initial
    val select =
        panel.countrySelect(value = initial, label = tr("Land der Organisation")) {
            // pinned = "": no entry is moved to the top, so no heuristic about "our" country is visible.
            val built = buildCountryListOptions(CountryListMode.COUNTRY, pinned = "")
            separatorAfter = built.separatorAfter
            options = listOf("" to gettext("Keine Angabe")) + built.options
        }
    val saveButton = newActionButton(ActionIcon.SAVE, tr("Speichern"), ButtonStyle.PRIMARY)
    panel.add(saveButton)
    saveButton.onClick {
        runGuardedAction(button = saveButton) {
            val wanted = select.value.orEmpty().ifEmpty { null }
            val result = guarded { rpcService<IOrganizationSettingsService>().updateOrganizationCountryCode(wanted) }
            if (result == null) {
                select.value = saved
            } else {
                saved = organizationCountryValue(result)
                select.value = saved
                notifySuccess(tr("Land der Organisation gespeichert."))
                onChanged()
            }
        }
    }
}
