package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import network.lapis.cloud.shared.domain.InvitationConsentEvidence
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.OwnInvitationConsentDto
import network.lapis.cloud.shared.rpc.IInvitationConsentService

/** The RPC surface of [InvitationConsentCard] -- an interface so DOM tests can drive the card without a server. Exceptions propagate. */
internal interface InvitationConsentApi {
    suspend fun own(): OwnInvitationConsentDto

    suspend fun grant(): OwnInvitationConsentDto

    suspend fun revoke(): OwnInvitationConsentDto
}

internal fun liveInvitationConsentApi(): InvitationConsentApi =
    object : InvitationConsentApi {
        override suspend fun own() = rpcService<IInvitationConsentService>().getOwnInvitationConsent()

        override suspend fun grant() = rpcService<IInvitationConsentService>().grantOwnInvitationConsent()

        override suspend fun revoke() = rpcService<IInvitationConsentService>().revokeOwnInvitationConsent()
    }

internal fun invitationConsentEvidenceLabel(evidence: InvitationConsentEvidence): String =
    when (evidence) {
        InvitationConsentEvidence.SELF_ONLINE -> gettext("online erteilt")
        InvitationConsentEvidence.WRITTEN_ON_FILE -> gettext("schriftlich hinterlegt")
    }

internal fun invitationConsentGapText(gap: InvitationConsentGap): String =
    when (gap) {
        InvitationConsentGap.NONE -> gettext("Es liegt keine Einwilligung vor.")
        InvitationConsentGap.REVOKED -> gettext("Die Einwilligung wurde widerrufen.")
        InvitationConsentGap.ADDRESS_CHANGED -> gettext("Die Einwilligung gilt für eine frühere E-Mail-Adresse.")
        InvitationConsentGap.ONLINE_NOT_ACCEPTED -> gettext("Online erteilte Einwilligungen werden derzeit nicht anerkannt.")
    }

/** V1.9.378 -- the member's own consent in e-mail invitations on "Meine Daten". The state is text, never a colour alone. */
internal class InvitationConsentCard(
    private val parent: SimplePanel,
    private val api: InvitationConsentApi,
    private val onChanged: () -> Unit,
    private val toastSuccess: (String) -> Unit = { notifySuccess(it) },
) {
    fun render(state: OwnInvitationConsentDto) {
        val root = parent.vPanel(spacing = 8) { addCssClasses("border rounded p-3") }
        root.h2(tr("Einwilligung in E-Mail-Einladungen")) { addCssClass("h5") }
        root.div(
            tr(
                "Mit Ihrer Einwilligung darf Ihre Organisation Sie per E-Mail zu Sitzungen einladen. Sie gilt für die " +
                    "Adresse, die bei der Einwilligung hinterlegt war, und Sie können sie jederzeit widerrufen.",
            ),
        ) { addCssClasses("text-muted small") }
        if (!state.consentRequired) {
            root.div(tr("Ihre Organisation verlangt derzeit keine Einwilligung."))
        }
        val active = state.active
        if (active != null) {
            root.div(
                gettext(
                    "Sie haben am %1 eingewilligt (%2).",
                    formatDate(active.grantedOn),
                    invitationConsentEvidenceLabel(active.evidence),
                ),
            )
            root.div {
                div(tr("Adresse der Einwilligung:")) { addCssClasses("text-muted small") }
                untrustedSpan(active.address) { addCssClass("fw-bold") }
            }
        }
        val gap = state.gap
        if (state.consentRequired) {
            root.div(
                when {
                    gap == null -> gettext("Ihre Einwilligung ist gültig.")
                    else -> invitationConsentGapText(gap)
                },
            ) { addCssClass("fw-bold") }
        }
        val mayGrant = state.consentRequired && state.onlineAccepted && state.addressVerified && gap != null
        if (state.consentRequired && gap != null && !mayGrant) {
            root.div(
                if (state.onlineAccepted) {
                    tr("Bitte bestätigen Sie zuerst Ihre E-Mail-Adresse.")
                } else {
                    tr("Bitte geben Sie Ihre Einwilligung schriftlich in der Geschäftsstelle ab.")
                },
            ) { addCssClasses("text-muted small") }
        }
        val buttons = root.buttonRow()
        if (mayGrant) {
            val grant = buttons.actionButton(ActionIcon.APPROVE, tr("Einwilligen"), style = ButtonStyle.PRIMARY)
            grant.onClick {
                runGuardedAction(grant) {
                    if (guarded { api.grant() } != null) toastSuccess(tr("Ihre Einwilligung wurde gespeichert."))
                    onChanged()
                }
            }
        }
        if (active != null) {
            val revoke = buttons.actionButton(ActionIcon.REMOVE, tr("Einwilligung widerrufen"), style = ButtonStyle.OUTLINEDANGER)
            revoke.onClick {
                confirmDialog(
                    title = tr("Einwilligung widerrufen"),
                    message =
                        tr(
                            "Nach dem Widerruf erhalten Sie keine Einladungen mehr per E-Mail, solange eine Einwilligung " +
                                "verlangt wird. Ihre Organisation lädt Sie dann auf anderem Weg ein.",
                        ),
                    confirmLabel = tr("Widerrufen"),
                    focusCancel = true,
                ) {
                    runGuardedAction(revoke) {
                        if (guarded { api.revoke() } != null) toastSuccess(tr("Ihre Einwilligung wurde widerrufen."))
                        onChanged()
                    }
                }
            }
        }
    }
}

/** Mounts the card on "Meine Daten". Not shown to a guest session (no member record of their own). */
internal fun renderInvitationConsentSection(
    container: SimplePanel,
    api: InvitationConsentApi = liveInvitationConsentApi(),
    toastSuccess: (String) -> Unit = { notifySuccess(it) },
) {
    val session = AppState.session ?: return
    if (session.isGuest) return
    lateinit var section: DataSection
    section =
        container.dataSection<OwnInvitationConsentDto>(
            isEmpty = { false },
            load = { guarded { api.own() } },
            render = { panel, state ->
                InvitationConsentCard(panel, api, onChanged = { section.reload() }, toastSuccess = toastSuccess).render(state)
            },
        )
    section.reload()
}
