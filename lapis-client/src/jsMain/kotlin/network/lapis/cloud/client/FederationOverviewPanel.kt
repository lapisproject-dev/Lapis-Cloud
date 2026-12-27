package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import network.lapis.cloud.shared.domain.FederationActorDto
import network.lapis.cloud.shared.rpc.IFederationService

private data class FederationOverview(
    val actor: FederationActorDto,
    val pendingInbound: Int,
)

/** V1.9.403: this server's own identifier and fingerprint, and whether requests wait. */
internal fun renderFederationOverview(panel: SimplePanel) {
    val data =
        panel.dataSection<FederationOverview>(
            isEmpty = { false },
            load = {
                val service = rpcService<IFederationService>()
                val actor = guarded { service.getLocalActor() }
                val pending = actor?.let { guarded { service.countPendingInbound() } }
                if (actor != null && pending != null) FederationOverview(actor, pending) else null
            },
            render = { body, overview -> renderOverviewContent(body, overview) },
        )
    data.reload()
}

private fun renderOverviewContent(
    panel: SimplePanel,
    overview: FederationOverview,
) {
    if (overview.pendingInbound > 0) {
        panel.div(className = "alert alert-info mb-0 federation-open-requests") {
            setAttribute("role", "status")
            content = gettext("Offene Verbindungsanfragen: %1. Sie finden sie unter „Server-Verbindungen“.", overview.pendingInbound)
        }
    }
    panel.h2(tr("Kennung dieses Servers")) { addCssClasses("h5 mt-2") }
    panel.div(tr("Diese Adresse geben Sie dem anderen Server für eine Verbindung."), className = "text-muted small")
    panel.foreignValue(overview.actor.actorUri, tr("Server-Kennung kopieren"))
    if (overview.actor.publicKeyFingerprintSha256.isNotBlank()) {
        panel.div(tr("Fingerabdruck des Schlüssels dieses Servers (SHA-256)"), className = "small text-muted mt-2")
        panel.untrustedDiv(overview.actor.publicKeyFingerprintSha256, className = "font-monospace small text-break")
    }
    overview.actor.trustAnchorEntityUri?.let {
        panel.div(tr("Kennung dieses Servers als Vertrauensanker"), className = "small text-muted mt-2")
        panel.foreignValue(it, tr("Anker-Kennung kopieren"))
    }
}

/** A long identifier in a code box with a copy button and an announced confirmation. */
private fun Container.foreignValue(
    value: String,
    copyLabel: String,
) {
    val row = div(className = "d-flex flex-wrap align-items-center gap-2")
    row.untrustedDiv(value, className = "font-monospace small text-break federation-uri")
    val status =
        div(className = "text-success small") {
            setAttribute("role", "status")
            setAttribute("aria-live", "polite")
        }
    row.copyToClipboardButton(copyLabel, { value }, status)
}
