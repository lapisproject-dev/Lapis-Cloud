package network.lapis.cloud.client

import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.html.link
import io.kvision.html.p
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationChannel
import network.lapis.cloud.shared.domain.MeetingInvitationGapsDto
import network.lapis.cloud.shared.domain.MeetingInvitationRecordInput
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MeetingUpdateInput
import network.lapis.cloud.shared.rpc.IMeetingInvitationMailService
import network.lapis.cloud.shared.rpc.IMeetingSeriesService

/*
 * V1.9.373 -- the parts of the Sitzung page that belong to the meeting series work: the line "aus der Reihe" with the notice deadline, the form
 * "Sitzung bearbeiten" and the block "Versand vermerken". All of them are offered only to those who may record for the Sitzung (`canManage` of
 * the page, mirror of `canRecordForMeeting`); the server checks again and answers a stale or forbidden call with a toast.
 */

internal fun invitationChannelLabel(channel: MeetingInvitationChannel): String =
    when (channel) {
        MeetingInvitationChannel.PDF -> tr("PDF")
        MeetingInvitationChannel.POST -> tr("Post")
        MeetingInvitationChannel.EMAIL -> tr("E-Mail")
        MeetingInvitationChannel.OTHER -> tr("Sonstiges")
    }

/** The origin and the deadline of the Sitzung: a link to its series, the notice deadline and the invitation badge. Nothing for a manual Sitzung. */
internal fun renderMeetingSeriesMeta(
    panel: SimplePanel,
    meeting: MeetingDto,
    canManage: Boolean,
) {
    if (!canManage) return
    val seriesId = meeting.seriesId
    val deadline = meeting.noticeDeadline
    if (seriesId == null && deadline == null) return
    val row = panel.hPanel(spacing = 8) { addCssClasses("align-items-center flex-wrap") }
    if (seriesId != null) {
        row.div(tr("Aus der Reihe:")) { addCssClasses("text-muted small") }
        row.link(tr("Zur Sitzungsreihe"), url = "#${meetingSeriesRoute(seriesId)}", className = "small")
    }
    if (deadline != null) {
        row.div(gettext("Ladungsfrist: %1", formatDate(deadline))) { addCssClasses("text-muted small") }
        row.invitationDeadlineBadge(meeting, organizationToday())
    }
    meeting.motionDeadline?.let { motionDeadline ->
        panel.div(
            if (meeting.motionDeadlinePassed) {
                gettext("Antragsfrist bis %1 (abgelaufen)", formatDate(motionDeadline))
            } else {
                gettext("Antragsfrist bis %1", formatDate(motionDeadline))
            },
        ) { addCssClasses("text-muted small") }
    }
    // The state of the automatic dispatch. A recorder without the right to manage the committee gets a refusal from the server: swallowed, no line.
    if (seriesId != null && deadline != null) {
        val statusLine = panel.div { addCssClasses("text-muted small") }
        AppScope.launch {
            val dispatches = quietly { rpcService<IMeetingInvitationMailService>().listMeetingInvitationDispatches(meeting.id) }
            val automatic = dispatches?.lastOrNull { it.automatic }
            if (automatic != null) {
                val gaps = loadInvitationGaps(meeting.id)
                statusLine.content =
                    if (gaps != null && gaps.mailEnabled && gaps.consentRequired) {
                        invitationStatusLine(gaps)
                    } else {
                        gettext("Automatisch versandt: %1 von %2 Einladungen zugestellt", automatic.sentCount, automatic.recipientCount)
                    }
            }
        }
    }
}

/** V1.9.378 -- the state while a consent is required: reached of the whole audience, and who is left (second sentence only if somebody is). */
internal fun invitationStatusLine(gaps: MeetingInvitationGapsDto): String {
    val reached =
        ngettext(
            "Per E-Mail eingeladen: %1 von %2 Mitglied.",
            "Per E-Mail eingeladen: %1 von %2 Mitgliedern.",
            gaps.audienceCount,
            gaps.sentCount,
            gaps.audienceCount,
        )
    val open = gaps.entries.size
    if (open == 0) return reached
    return reached + " " +
        ngettext(
            "%1 Mitglied muss auf anderem Weg eingeladen werden.",
            "%1 Mitglieder müssen auf anderem Weg eingeladen werden.",
            open,
            open,
        )
}

/** "Sitzung bearbeiten": title, date, place and format of a PLANNED Sitzung (the server refuses an opened one with a conflict). */
internal fun renderMeetingEditSection(
    panel: SimplePanel,
    meeting: MeetingDto,
    canManage: Boolean,
    onChanged: () -> Unit,
) {
    if (!canManage || meeting.status != MeetingStatus.PLANNED) return
    val host = panel.vPanel(spacing = 6)
    host.disclosure(tr("Sitzung bearbeiten"), "lapis-edit-meeting") {
        val form = lapisForm()
        val title = form.textField(label = tr("Titel"), value = meeting.title, required = true)
        val at = form.localDateTimeFields(label = gettext("Termin"), value = meeting.scheduledAt, required = true)
        val location = form.textField(label = tr("Ort"), value = meeting.location)
        val format =
            form.selectField(
                label = tr("Format"),
                options = MeetingFormat.entries.map { it.name to meetingFormatLabel(it) },
                value = meeting.format.name,
                required = true,
            )
        if (meeting.seriesId != null && meeting.noticeDeadline != null) {
            div(tr("Ändern Sie den Termin, verschiebt sich die Ladungsfrist um dieselbe Zahl von Tagen.")) {
                addCssClasses("text-muted small")
            }
        }
        val save = newActionButton(ActionIcon.SAVE, tr("Sitzung speichern"), ButtonStyle.PRIMARY)
        form.buttons(primary = save)
        val snapshot = form.snapshot()
        val baseline = snapshot.values()
        leaveGuard { snapshot.values() != baseline }
        save.onClick {
            form.submit(save) {
                val scheduledAt = at.dateTimeOrNull() ?: return@submit
                val result =
                    guarded {
                        rpcService<IMeetingSeriesService>().updateMeeting(
                            meeting.id,
                            MeetingUpdateInput(
                                title = title.value.trim(),
                                scheduledAt = scheduledAt,
                                location = location.value.trim().takeIf { it.isNotEmpty() },
                                format = MeetingFormat.valueOf(format.value),
                            ),
                        )
                    }
                if (result != null) {
                    notifySuccess(tr("Die Sitzung wurde gespeichert."))
                    if (result.linkedEventDiffers) {
                        notifyInfo(tr("Die verknüpfte Veranstaltung weicht jetzt von der Sitzung ab. Bitte gleichen Sie sie ab."))
                    }
                    onChanged()
                }
            }
        }
    }
}

/**
 * "Versand vermerken": the person who sent the invitation notes channel and day. The system sends nothing here. A recorded dispatch can be
 * changed or removed again. Only for a PLANNED Sitzung; shown to everyone who may record, not only to BOARD/ADMIN (who alone may SEND).
 */
internal fun renderInvitationRecordSection(
    panel: SimplePanel,
    meeting: MeetingDto,
    onChanged: () -> Unit,
) {
    if (meeting.status != MeetingStatus.PLANNED) return
    panel.h2(tr("Versand vermerken")) { addCssClass("h6") }
    panel.p(
        tr("Hier halten Sie fest, dass Sie die Einladung selbst versandt haben. Das System verschickt dabei nichts."),
        className = "text-muted small mb-0",
    )
    val confirmedAt = meeting.invitationConfirmedAt
    val channel = meeting.invitationChannel
    val sentOn = meeting.invitationSentOn
    if (confirmedAt != null && channel != null && sentOn != null) {
        panel.div(gettext("Versand vermerkt: %1 am %2", invitationChannelLabel(channel), formatDate(sentOn)))
        val clear = panel.actionButton(ActionIcon.REMOVE, tr("Vermerk löschen"), style = ButtonStyle.OUTLINEDANGER)
        clear.onClick {
            confirmDialog(
                title = tr("Vermerk löschen"),
                message = tr("Der Vermerk über den Versand der Einladung wird gelöscht."),
                confirmLabel = tr("Vermerk löschen"),
                focusCancel = true,
            ) {
                AppScope.launch {
                    if (guarded { rpcService<IMeetingSeriesService>().clearMeetingInvitationRecord(meeting.id) } != null) {
                        notifyInfo(tr("Der Vermerk wurde gelöscht."))
                        onChanged()
                    }
                }
            }
        }
    }
    val host = panel.vPanel(spacing = 6)
    host.disclosure(
        if (confirmedAt != null) tr("Vermerk ändern") else tr("Versand vermerken"),
        "lapis-record-invitation",
    ) {
        val form = lapisForm()
        val channelField =
            form.selectField(
                label = tr("Versandart"),
                options = MeetingInvitationChannel.entries.map { it.name to invitationChannelLabel(it) },
                value = (channel ?: MeetingInvitationChannel.EMAIL).name,
                required = true,
            )
        val today = organizationToday()
        val dayField =
            form.localDateField(
                label = tr("Versandt am"),
                value = sentOn ?: today,
                required = true,
                max = today,
                rule = { date ->
                    if (date >
                        today
                    ) {
                        FieldCheck.Invalid(gettext("Der Tag darf nicht in der Zukunft liegen."))
                    } else {
                        FieldCheck.Ok
                    }
                },
            )
        val save = newActionButton(ActionIcon.SAVE, tr("Vermerk speichern"), ButtonStyle.PRIMARY)
        form.buttons(primary = save)
        save.onClick {
            form.submit(save) {
                val day = dayField.localDateOrNull() ?: return@submit
                val saved =
                    guarded {
                        rpcService<IMeetingSeriesService>().recordMeetingInvitation(
                            meeting.id,
                            MeetingInvitationRecordInput(channel = MeetingInvitationChannel.valueOf(channelField.value), sentOn = day),
                        )
                    }
                if (saved != null) {
                    notifySuccess(tr("Der Versand wurde vermerkt."))
                    onChanged()
                }
            }
        }
    }
}
