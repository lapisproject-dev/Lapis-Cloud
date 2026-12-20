package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import kotlinx.browser.document
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingInvitationGapEntryDto
import network.lapis.cloud.shared.domain.MeetingInvitationGapReason
import network.lapis.cloud.shared.domain.MeetingInvitationGapsDto
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.rpc.IMeetingInvitationMailService
import org.w3c.dom.HTMLElement

/** V1.9.378 -- id of the heading of the section "Einladung" of the Sitzung page (the PDF invitation for those not reached by mail). */
internal const val EINLADUNG_HEADING_ID = "lapis-einladung-heading"

private const val GAP_BODY_ID = "lapis-invitation-gaps"

/** A refusal (no right to manage the committee) or a failed call stays silent: this is an additional hint, never an error of the page. */
internal suspend fun loadInvitationGaps(meetingId: String): MeetingInvitationGapsDto? =
    quietly { rpcService<IMeetingInvitationMailService>().getMeetingInvitationGaps(meetingId) }

internal fun invitationGapReasonLabel(reason: MeetingInvitationGapReason): String =
    when (reason) {
        MeetingInvitationGapReason.NO_CONSENT -> gettext("keine Einwilligung")
        MeetingInvitationGapReason.CONSENT_REVOKED -> gettext("Einwilligung widerrufen")
        MeetingInvitationGapReason.CONSENT_OLD_ADDRESS -> gettext("Einwilligung für frühere Adresse")
        MeetingInvitationGapReason.CONSENT_ONLINE_ONLY -> gettext("nur online eingewilligt")
        MeetingInvitationGapReason.NO_ADDRESS -> gettext("keine E-Mail-Adresse")
        MeetingInvitationGapReason.DELIVERY_FAILED -> gettext("Zustellung fehlgeschlagen")
        MeetingInvitationGapReason.DELIVERY_UNCERTAIN -> gettext("Zustellung ungewiss")
        MeetingInvitationGapReason.DELIVERY_CANCELLED -> gettext("Versand abgebrochen")
    }

/**
 * V1.9.378 -- who of the audience has to be invited another way (only while the invitation mail is switched on and somebody is missing), and,
 * once the invitation was recorded as sent, a standing hint above it. No checkbox, nothing is blocked.
 */
internal fun renderInvitationGapDisclosure(
    panel: SimplePanel,
    meeting: MeetingDto,
    canManage: Boolean,
    isBoardOrAdmin: Boolean,
    load: suspend (String) -> MeetingInvitationGapsDto? = ::loadInvitationGaps,
) {
    if (!canManage || meeting.status != MeetingStatus.PLANNED) return
    val host = panel.vPanel(spacing = 6)
    AppScope.launch {
        val gaps = load(meeting.id) ?: return@launch
        if (!gaps.mailEnabled || gaps.entries.isEmpty()) return@launch
        renderGaps(host, meeting, gaps, isBoardOrAdmin)
    }
}

private fun renderGaps(
    host: SimplePanel,
    meeting: MeetingDto,
    gaps: MeetingInvitationGapsDto,
    isBoardOrAdmin: Boolean,
) {
    val hintHost = host.vPanel(spacing = 4)
    var opener: (() -> Unit)? = null
    if (meeting.invitationConfirmedAt != null) {
        val count = gaps.entries.size
        hintHost.div(
            ngettext(
                "Nicht per E-Mail eingeladen: %1 Mitglied. Bitte laden Sie dieses auf anderem Weg ein.",
                "Nicht per E-Mail eingeladen: %1 Mitglieder. Bitte laden Sie diese auf anderem Weg ein.",
                count,
                count,
            ),
        ) { addCssClasses("alert alert-secondary mb-0") }
        // A button, not a "#..." link: the application routes on the hash.
        val jump = hintHost.actionButton(ActionIcon.VIEW, tr("Liste anzeigen"), style = ButtonStyle.LINK)
        jump.addCssClass("px-0")
        jump.setAttribute("aria-controls", GAP_BODY_ID)
        jump.onClick { opener?.invoke() }
    }
    val toggle =
        host.disclosure(tr("Mitglieder, die Sie auf anderem Weg einladen müssen"), GAP_BODY_ID) {
            plainDataTable(
                columns = gapColumns(),
                rows = gaps.entries,
                label = gettext("Mitglieder, die Sie auf anderem Weg einladen müssen"),
            )
            if (isBoardOrAdmin) {
                val pdf = actionButton(ActionIcon.VIEW, tr("Zur PDF-Einladung"), style = ButtonStyle.LINK)
                pdf.addCssClass("px-0")
                pdf.onClick {
                    (document.getElementById(EINLADUNG_HEADING_ID) as? HTMLElement)?.let {
                        it.scrollIntoView()
                        it.focus()
                    }
                }
            } else {
                div(tr("Die Einladung per Post erstellt der Vorstand.")) { addCssClasses("text-muted small") }
            }
        }
    opener = {
        if (toggle.getElement()?.getAttribute("aria-expanded") != "true") toggle.getElement().unsafeCast<HTMLElement>().click()
        toggle.getElement()?.focus()
    }
}

private fun gapColumns(): List<DataColumn<MeetingInvitationGapEntryDto>> =
    listOf(
        DataColumn(title = tr("Name"), primary = true) { cell, entry -> cell.untrustedSpan(entry.displayName) },
        DataColumn(title = tr("Grund")) { cell, entry -> cell.div(invitationGapReasonLabel(entry.reason)) },
        DataColumn(title = tr("Postanschrift")) { cell, entry -> cell.div(if (entry.hasPostalAddress) tr("Ja") else tr("Nein")) },
    )
