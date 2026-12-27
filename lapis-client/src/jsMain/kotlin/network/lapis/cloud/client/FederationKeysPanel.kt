package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.domain.TrustAnchorSigningKeyDto
import network.lapis.cloud.shared.domain.TrustAnchorSigningKeyStatus
import network.lapis.cloud.shared.rpc.ITrustAnchorService

/** V1.9.403: the signing keys of this server as a Trust Anchor. Only key ids, states and dates -- no key material. */
internal fun renderFederationKeys(panel: SimplePanel) {
    panel.h2(tr("Signaturschlüssel des Vertrauensankers")) { addCssClasses("h5 mt-1") }
    lateinit var data: DataSection
    val message = panel.federationMessage()
    val rotate = panel.actionButton(ActionIcon.REFRESH, tr("Schlüssel wechseln"), style = ButtonStyle.OUTLINEPRIMARY)
    rotate.onConsequentialClick {
        confirmDialog(
            title = tr("Signaturschlüssel wechseln?"),
            message =
                gettext(
                    "Ein neuer Schlüssel signiert ab sofort. Bisherige Unterschriften bleiben gültig, bis Sie den alten widerrufen.",
                ),
            confirmLabel = tr("Schlüssel wechseln"),
            confirmStyle = ButtonStyle.PRIMARY,
            focusCancel = true,
        ) {
            stepUpDialog(StepUpPurpose.FEDERATION_KEY_ROTATE, message = tr("Bitte bestätigen Sie diese Aktion mit Ihrem Passwort.")) {
                runGuardedAction(button = rotate) {
                    if (federationGuarded(message) { rpcService<ITrustAnchorService>().rotateSigningKey() } != null) data.reload()
                }
            }
        }
    }
    data =
        panel.dataSection<List<TrustAnchorSigningKeyDto>>(
            isEmpty = { it.isEmpty() },
            load = { guarded { rpcService<ITrustAnchorService>().listSigningKeys() } },
            render = { body, keys ->
                val list = body.div { setAttribute("role", "list") }
                keys.forEach { renderKeyRow(list, it) { data.reload() } }
            },
        )
    data.reload()
}

private fun renderKeyRow(
    list: Container,
    key: TrustAnchorSigningKeyDto,
    reload: () -> Unit,
) {
    val row = list.div(className = "border-bottom py-2 federation-key-row") { setAttribute("role", "listitem") }
    row.untrustedDiv(key.kid, className = "font-monospace small text-break")
    val line = row.div(className = "d-flex flex-wrap align-items-center gap-2 small")
    line.statusBadge(trustKeyStatusLabel(key.status), trustKeyStatusColor(key.status))
    line.div(gettext("Erzeugt: %1", formatSystemDateTime(key.createdAt)), className = "text-muted")
    key.retiredAt?.let { line.div(gettext("Abgelöst: %1", formatSystemDateTime(it)), className = "text-muted") }
    key.revokedAt?.let { line.div(gettext("Widerrufen: %1", formatSystemDateTime(it)), className = "text-muted") }
    if (key.status == TrustAnchorSigningKeyStatus.REVOKED) return
    val message = row.federationMessage()
    val active = key.status == TrustAnchorSigningKeyStatus.ACTIVE
    row.actionButton(ActionIcon.REMOVE, tr("Widerrufen"), style = ButtonStyle.OUTLINEDANGER, small = true) {
        onConsequentialClick {
            confirmDialog(
                title = tr("Signaturschlüssel widerrufen?"),
                message =
                    if (active) {
                        gettext(
                            "Dieser Schlüssel ist aktiv. Er wird sofort ungültig, und es wird sofort ein neuer Schlüssel erzeugt.",
                        )
                    } else {
                        gettext("Unterschriften mit diesem Schlüssel werden ab sofort nicht mehr anerkannt.")
                    },
                confirmLabel = tr("Widerrufen"),
                confirmIcon = ActionIcon.REMOVE,
                extraLines = listOf(sanitizeUntrustedI18nText(key.kid)),
                focusCancel = true,
            ) {
                stepUpDialog(
                    StepUpPurpose.FEDERATION_KEY_REVOKE,
                    subject = key.kid,
                    message = tr("Bitte bestätigen Sie diese Aktion mit Ihrem Passwort."),
                ) {
                    runGuardedAction(button = null) {
                        if (federationGuarded(message) { rpcService<ITrustAnchorService>().revokeSigningKey(key.kid) } != null) reload()
                    }
                }
            }
        }
    }
}
