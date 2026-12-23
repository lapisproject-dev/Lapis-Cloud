package network.lapis.cloud.client

import io.kvision.form.text.textArea
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.li
import io.kvision.html.p
import io.kvision.html.ul
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import kotlinx.browser.window
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Welle V1.4.1a "Öffentliche Website-Integration" -- ADMIN-only, READ-ONLY screen. Kein
 * Einstellungsscreen: `LAPIS_EMBED_ALLOWED_ORIGINS` wird ausschließlich aus der Umgebungsvariable
 * beim Serverstart gelesen (siehe `network.lapis.cloud.server.embed.EmbedConfig` KDoc "env-only,
 * niemals in der Datenbank persistiert") -- ein kompromittierter ADMIN-Account darf keine fremde
 * Origin autorisieren können. Diese Seite zeigt ausschließlich, was der Server beim Start geladen
 * hat, und speichert nichts.
 *
 * Rollen-Verifikation: `Routing.kt` gattert [Routes.EMBED_INTEGRATION] auf
 * [network.lapis.cloud.shared.domain.AccountRole.ADMIN] -- identisch zu [Routes.BACKUP], dem ersten
 * ADMIN-only-Screen dieses Clients (siehe dessen KDoc).
 */
fun renderEmbedIntegrationScreen(container: SimplePanel) {
    val root =
        container.pageShell(PageWidth.FORM, spacing = 14)
    root.pageHeader(tr("Website-Integration"), intro = PageIntros.forRoute(Routes.EMBED_INTEGRATION))

    val statusPanel = root.vPanel(spacing = 6)
    statusPanel.p(tr("Lädt …"))

    AppScope.launch {
        val status = EmbedIntegrationHttp.fetchStatus()
        statusPanel.removeAll()
        if (status == null) {
            statusPanel.p(tr("Status konnte nicht geladen werden."))
            return@launch
        }
        renderStatusBlock(statusPanel, status)
        if (status.enabled) {
            renderSnippetBlock(root, status.publicBaseUrl, status.membershipApplicationOpen)
            renderChecklistBlock(root)
        }
    }
}

/** The plain-language reason why the donation widget is unavailable; the server sends a machine code. */
internal fun donationWidgetReasonText(code: String?): String =
    when (code) {
        "EMBED_DISABLED" -> gettext("Das Einbinden auf fremden Websites ist auf diesem Server ausgeschaltet.")
        "STRIPE_NOT_CONFIGURED" -> gettext("Stripe ist auf diesem Server nicht eingerichtet.")
        "GATEWAY_DISABLED" -> gettext("Die Online-Zahlung ist in den Einstellungen ausgeschaltet.")
        "AMOUNT_RANGE_EMPTY" -> gettext("Für Spenden ist kein gültiger Betragsbereich festgelegt.")
        else -> gettext("Der Grund ist nicht bekannt.")
    }

private fun renderStatusBlock(
    panel: SimplePanel,
    status: EmbedAdminStatus,
) {
    panel.h2(tr("Zustand")) { addCssClass("h5") }
    panel.p(if (status.enabled) tr("Aktiviert: Ja") else tr("Aktiviert: Nein"))
    if (status.enabled) {
        panel.p(gettext("Freigeschaltete Website-Adressen (%1):", status.allowedOrigins.size))
        val list = panel.ul()
        status.allowedOrigins.forEach { origin -> list.li(origin) }
    }
    panel.p(
        tr(
            "Diese Liste legt der Betreiber des Servers fest; sie lässt sich hier nicht ändern.",
        ),
    ) { addCssClasses("text-muted small") }
    if (status.donationWidgetAvailable) {
        panel.p(tr("Spenden-Widget: verfügbar"))
    } else {
        panel.p(gettext("Spenden-Widget: nicht verfügbar. %1", donationWidgetReasonText(status.donationWidgetUnavailableReason)))
    }
}

private fun renderSnippetBlock(
    root: SimplePanel,
    publicBaseUrl: String,
    membershipApplicationOpen: Boolean = true,
) {
    root.h2(tr("Einbindungs-Code")) { addCssClass("h5") }
    val snippet = buildEmbedSnippet(publicBaseUrl, includeJoin = membershipApplicationOpen)
    if (!membershipApplicationOpen) {
        root.p(
            tr("Der Baustein „Mitglied werden“ ist ausgeblendet, weil der Online-Mitgliedsantrag ausgeschaltet ist."),
        ) { addCssClasses("text-muted small") }
    }
    // `readonly` über KVisions typisierte Eigenschaft (sie steht in der Attribut-Map und überlebt Re-Render UND Sprachwechsel);
    // das frühere rohe `getElement()?.setAttribute` ging beim Sprachwechsel verloren (Root wird neu aufgebaut).
    root.textArea(value = snippet, rows = 12) {
        addCssClasses("font-monospace small")
        readonly = true
    }
    root.p(
        tr("Ersetzen Sie \"ihre-veranstaltung\" durch den Slug Ihrer Veranstaltung — sonst rendert das Anmelde-Widget nicht."),
    ) { addCssClasses("text-muted small") }
    val copyLabel = tr("Kopieren")
    val copiedLabel = tr("Kopiert")
    lateinit var copyButton: Button
    copyButton =
        root.button(copyLabel, style = ButtonStyle.SECONDARY) {
            onClick {
                copyToClipboard(snippet) {
                    copyButton.text = copiedLabel
                    AppScope.launch {
                        delay(2000)
                        copyButton.text = copyLabel
                    }
                }
            }
        }
}

private fun renderChecklistBlock(root: SimplePanel) {
    root.h2(tr("Prüf-Checkliste")) { addCssClass("h5") }
    val list = root.ul()
    list.li(tr("Skript geladen?"))
    list.li(tr("Origin freigeschaltet?"))
    list.li(tr("Konsolenmeldung vorhanden?"))
}

/**
 * D6-Muster (siehe `ConferenceScreen.showInviteTextFallback`): kein Toast, kein Dialog, keine
 * Animation -- nur der Label-Wechsel des Aufrufers. Bei fehlender/blockierter Clipboard-API wird
 * [onCopied] trotzdem NICHT aufgerufen (ehrliches Fehlschlagen statt eines irreführenden "Kopiert").
 */
private fun copyToClipboard(
    text: String,
    onCopied: () -> Unit,
) {
    val clipboard: dynamic = window.navigator.asDynamic().clipboard
    if (clipboard == null || clipboard == undefined) return
    val promise: dynamic = clipboard.writeText(text)
    promise.then({ onCopied() }, {})
}
