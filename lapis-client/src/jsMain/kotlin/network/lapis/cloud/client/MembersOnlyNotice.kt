package network.lapis.cloud.client

import io.kvision.html.p
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel

internal fun renderMembersOnlyNotice(container: SimplePanel) {
    val root = container.pageShell(PageWidth.WIDE, spacing = 14)
    root.pageHeader(tr("Nur für Mitglieder"))
    root.p(tr("Dieser Bereich steht nur Mitgliedern der Organisation offen."), className = "text-muted")
}
