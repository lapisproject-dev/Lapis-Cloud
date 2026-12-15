package network.lapis.cloud.client

import io.kvision.i18n.gettext
import network.lapis.cloud.shared.domain.MeetingDto

/*
 * V1.9.376 -- the pure part of the motion scheduling form: which Sitzung is preselected, how an option reads and what blocks the submit. The server
 * decides (it computes `motionDeadlinePassed` in the instance zone and checks again in `scheduleMotion`); this only mirrors it for the form.
 */

internal const val URGENT_REASON_MIN = 20
internal const val URGENT_REASON_MAX = 1000

/** What keeps the scheduling form from being submitted; `null` = nothing. */
internal enum class ScheduleFormProblem {
    /** The motion deadline of the Sitzung has passed and "urgent" is not ticked. */
    URGENT_REQUIRED,

    /** "Urgent" is ticked, but the reason is shorter than [URGENT_REASON_MIN] or longer than [URGENT_REASON_MAX] characters (trimmed). */
    REASON_LENGTH,
}

/** The earliest Sitzung (by date) whose motion deadline is still open; if all have passed, the first one of the list. `null` for an empty list. */
internal fun defaultScheduleMeetingId(meetings: List<MeetingDto>): String? {
    val open = meetings.filter { !it.motionDeadlinePassed }
    return (open.ifEmpty { meetings }).minByOrNull { it.scheduledAt }?.id
}

/** "Title (date)", plus the note that the deadline has passed. The title is member-controlled free text: the caller sanitizes the composed result. */
internal fun scheduleOptionLabel(meeting: MeetingDto): String {
    val base = gettext("%1 (%2)", meeting.title, formatDateTime(meeting.scheduledAt))
    return if (meeting.motionDeadlinePassed) gettext("%1 – Antragsfrist abgelaufen", base) else base
}

internal fun scheduleFormProblem(
    meeting: MeetingDto?,
    urgent: Boolean,
    reason: String,
): ScheduleFormProblem? {
    if (meeting == null || !meeting.motionDeadlinePassed) return null
    if (!urgent) return ScheduleFormProblem.URGENT_REQUIRED
    val length = reason.trim().length
    return if (length < URGENT_REASON_MIN || length > URGENT_REASON_MAX) ScheduleFormProblem.REASON_LENGTH else null
}
