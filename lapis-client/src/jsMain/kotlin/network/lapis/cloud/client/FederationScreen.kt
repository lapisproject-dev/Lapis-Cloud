package network.lapis.cloud.client

import io.kvision.html.div
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import kotlinx.coroutines.launch

/** V1.9.403: the tab keys of the federation page; a deep link `?tab=` is resolved against exactly this list. */
internal val FEDERATION_TAB_KEYS = listOf("uebersicht", "verbindungen", "schluessel", "vertrauensanker")

internal fun resolveFederationTab(raw: String?): String = raw?.trim()?.lowercase()?.takeIf { it in FEDERATION_TAB_KEYS } ?: "uebersicht"

/**
 * V1.9.403 "Föderation" -- `/organization/federation`, ADMIN only (the server gates every call). Reached from the section "Föderation" of the
 * Organisation page; there is no sidebar entry of its own. Everything that comes from a foreign server (addresses, hosts, key ids) is shown
 * only through the `untrusted*` helpers.
 */
fun renderFederationScreen(
    container: SimplePanel,
    tab: String?,
) {
    val root = container.pageShell(PageWidth.WIDE, spacing = 14)
    root.overviewBackButton(Routes.ORGANIZATION, tr("Zur Organisation"))
    root.pageHeader(tr("Föderation"), intro = PageIntros.forRoute(Routes.ORGANIZATION_FEDERATION))
    root.p(
        tr("Diese Seite ist nur für Administratoren. Folgenreiche Aktionen bestätigen Sie mit Ihrem Passwort."),
        className = "text-muted small",
    )
    if (!stepUpUsable()) {
        root.div(stepUpUnavailableText(), className = "alert alert-warning small mb-0 federation-no-step-up") {
            setAttribute("role", "note")
        }
    }
    val rendered = mutableSetOf<String>()
    lateinit var tabs: PageTabsHandle<String>
    val labels =
        mapOf(
            "uebersicht" to tr("Übersicht"),
            "verbindungen" to tr("Server-Verbindungen"),
            "schluessel" to tr("Signaturschlüssel"),
            "vertrauensanker" to tr("Vertrauensanker"),
        )
    tabs =
        root.pageTabs(
            tabs =
                FEDERATION_TAB_KEYS.map {
                    PageTab(key = it, label = labels.getValue(it), tabId = "federation-tab-$it", panelId = "federation-panel-$it")
                },
            selected = resolveFederationTab(tab),
            ariaLabel = tr("Bereiche der Föderation"),
        ) { key, panel ->
            if (rendered.add(key)) renderFederationTab(key, panel) { count -> setPendingCount(tabs, count) }
        }
    // The number of open requests is shown in the tab name, also before that tab was opened.
    AppScope.launch {
        loadPendingInbound()?.let { setPendingCount(tabs, it) }
    }
}

private fun setPendingCount(
    tabs: PageTabsHandle<String>,
    count: Int,
) {
    val label = if (count > 0) gettext("Server-Verbindungen (%1 offen)", count) else gettext("Server-Verbindungen")
    tabs.setLabel("verbindungen", label)
}

private fun renderFederationTab(
    key: String,
    panel: SimplePanel,
    onPendingCount: (Int) -> Unit,
) {
    when (key) {
        "uebersicht" -> renderFederationOverview(panel)
        "verbindungen" -> renderFederationRelationships(panel, onPendingCount)
        "schluessel" -> renderFederationKeys(panel)
        else -> renderFederationTrustAnchor(panel)
    }
}
