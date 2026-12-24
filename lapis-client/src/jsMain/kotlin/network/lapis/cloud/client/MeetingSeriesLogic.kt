package network.lapis.cloud.client

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.daysUntil
import kotlinx.datetime.minus
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.domain.MeetingDto
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingSeriesInput
import network.lapis.cloud.shared.domain.MeetingSeriesTemplateItemInput
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.RecurrenceRuleInput

/*
 * V1.9.373 -- the pure, DOM-free part of the meeting-series client: the invitation-deadline state of a Sitzung, the form rules of a series
 * (a convenience mirror of `MeetingSeriesService.validate` -- the server stays authoritative and its own refusal always wins), the input
 * builder and the template-item list operations. Texts are NOT built here (the screen owns every tr()/gettext call); this file only decides.
 */

/** Mirror of the server limit of agenda items every generated Sitzung starts with. */
internal const val MEETING_SERIES_MAX_TEMPLATE_ITEMS = 30
internal const val MEETING_SERIES_TITLE_MAX = 280
internal const val MEETING_SERIES_TEMPLATE_TITLE_MAX = 300
internal const val MEETING_SERIES_TEMPLATE_DESCRIPTION_MAX = 4000
internal const val MEETING_SERIES_LOCATION_MAX = 300
internal const val MEETING_SERIES_LEAD_MIN = 1
internal const val MEETING_SERIES_LEAD_MAX = 180
internal const val MEETING_SERIES_NOTICE_MAX = 90
internal const val MEETING_SERIES_REMINDER_MAX = 90
internal const val MEETING_SERIES_MOTION_DEADLINE_MAX = 90
internal const val MEETING_SERIES_AUTO_BUFFER_MAX = 14
internal const val MEETING_SERIES_AUTO_BUFFER_DEFAULT = 2

/** Days before the deadline from which the invitation counts as "due soon". */
internal const val INVITATION_DUE_SOON_DAYS = 7

/** The state of the invitation of a PLANNED Sitzung of a series (see [invitationDeadlineState]). */
internal enum class InvitationDeadlineState { RECORDED, OVERDUE, DUE, OPEN }

/**
 * The invitation state of [meeting] on [today], or `null` when there is nothing to say (not PLANNED, or no notice deadline). A recorded
 * dispatch wins over everything; the deadline day itself is not overdue yet; "due" covers the last [INVITATION_DUE_SOON_DAYS] days incl. the
 * deadline day.
 */
internal fun invitationDeadlineState(
    meeting: MeetingDto,
    today: LocalDate,
): InvitationDeadlineState? {
    val deadline = meeting.noticeDeadline
    if (meeting.status != MeetingStatus.PLANNED || deadline == null) return null
    if (meeting.invitationConfirmedAt != null) return InvitationDeadlineState.RECORDED
    val daysLeft = today.daysUntil(deadline)
    return when {
        daysLeft < 0 -> InvitationDeadlineState.OVERDUE
        daysLeft <= INVITATION_DUE_SOON_DAYS -> InvitationDeadlineState.DUE
        else -> InvitationDeadlineState.OPEN
    }
}

/** The title the server gives a generated Sitzung: template, an en dash and the German date (`dd.MM.yyyy`) of the slot. */
internal fun meetingSeriesTitleExample(
    template: String,
    date: LocalDate,
): String = "${template.trim()} – ${pad2(date.dayOfMonth)}.${pad2(date.monthNumber)}.${pad4(date.year)}"

/** The fields of the series form an error can belong to (focus target and `aria-describedby` owner). */
internal enum class MeetingSeriesField {
    TITLE,
    START,
    RULE,
    END_DATE,
    LEAD_DAYS,
    NOTICE_DAYS,
    REMINDER_DAYS,
    LOCATION,
    MOTION_DEADLINE_DAYS,
    AUTO_BUFFER_DAYS,
}

/** The reasons a field can be refused; the screen turns each into one static sentence. */
internal enum class MeetingSeriesFieldProblem {
    TITLE_LENGTH,
    START_MISSING,
    START_NOT_FUTURE,
    RULE_MISSING,
    END_BEFORE_START,
    LEAD_RANGE,
    NOTICE_RANGE,
    NOTICE_LONGER_THAN_LEAD,
    REMINDER_RANGE,
    REMINDER_LONGER_THAN_LEAD,
    LOCATION_LENGTH,
    MOTION_DEADLINE_RANGE,
    MOTION_DEADLINE_LONGER_THAN_LEAD,
    AUTO_BUFFER_RANGE,
    AUTO_REQUIRES_NOTICE,
    AUTO_BUFFER_EXCEEDS_LEAD,
}

internal data class MeetingSeriesFieldError(
    val field: MeetingSeriesField,
    val problem: MeetingSeriesFieldProblem,
)

/** What the form holds; the numbers are the raw texts (blank notice = no notice period). */
internal data class MeetingSeriesFormState(
    val titleTemplate: String,
    val dtstart: LocalDateTime?,
    val rule: RecurrenceRuleInput?,
    val endsOn: LocalDate?,
    val leadDays: String,
    val noticeDays: String,
    val reminderDays: String,
    val location: String,
    val format: MeetingFormat = MeetingFormat.IN_PERSON,
    val chairMemberId: String? = null,
    val minuteTakerMemberId: String? = null,
    // V1.9.375: settings without a form field yet; carried through unchanged so that saving the form never resets them.
    val minorityQuorumPercent: Int? = null,
    val minorityDeadlineDays: Int? = null,
    val termElectionLeadDays: Int? = null,
    val quorumReliefOnRepeat: Boolean = false,
    // V1.9.376: motion deadline (blank = none) and the automatic invitation (switch + buffer in days before the notice deadline).
    val motionDeadlineDays: String = "",
    val autoInvitationEnabled: Boolean = false,
    val autoBufferDays: String = MEETING_SERIES_AUTO_BUFFER_DEFAULT.toString(),
)

private fun String.wholeNumberOrNull(): Int? = trim().toIntOrNull()

/**
 * The convenience mirror of the server rules, in the order of the form. [requireFutureStart] is `true` for a new series and for an edit that
 * changes the rule or the start (an unchanged anchor of a running series may lie in the past). The rule "notice period <= shortest distance
 * between two Sitzungen" cannot be computed here; the server answers it.
 */
internal fun validateMeetingSeriesForm(
    form: MeetingSeriesFormState,
    now: LocalDateTime,
    requireFutureStart: Boolean,
): List<MeetingSeriesFieldError> {
    val errors = mutableListOf<MeetingSeriesFieldError>()

    fun add(
        field: MeetingSeriesField,
        problem: MeetingSeriesFieldProblem,
    ) {
        errors += MeetingSeriesFieldError(field, problem)
    }

    val title = form.titleTemplate.trim()
    if (title.isEmpty() || title.length > MEETING_SERIES_TITLE_MAX) add(MeetingSeriesField.TITLE, MeetingSeriesFieldProblem.TITLE_LENGTH)
    val start = form.dtstart
    if (start == null) {
        add(MeetingSeriesField.START, MeetingSeriesFieldProblem.START_MISSING)
    } else if (requireFutureStart && start <= now) {
        add(MeetingSeriesField.START, MeetingSeriesFieldProblem.START_NOT_FUTURE)
    }
    if (form.rule == null) add(MeetingSeriesField.RULE, MeetingSeriesFieldProblem.RULE_MISSING)
    val endsOn = form.endsOn
    if (start != null && endsOn != null && endsOn < start.date) add(MeetingSeriesField.END_DATE, MeetingSeriesFieldProblem.END_BEFORE_START)
    val lead = form.leadDays.wholeNumberOrNull()
    if (lead == null || lead !in MEETING_SERIES_LEAD_MIN..MEETING_SERIES_LEAD_MAX) {
        add(MeetingSeriesField.LEAD_DAYS, MeetingSeriesFieldProblem.LEAD_RANGE)
    }
    if (form.noticeDays.isNotBlank()) {
        val notice = form.noticeDays.wholeNumberOrNull()
        if (notice == null || notice !in 0..MEETING_SERIES_NOTICE_MAX) {
            add(MeetingSeriesField.NOTICE_DAYS, MeetingSeriesFieldProblem.NOTICE_RANGE)
        } else if (lead != null && notice > lead) {
            add(MeetingSeriesField.NOTICE_DAYS, MeetingSeriesFieldProblem.NOTICE_LONGER_THAN_LEAD)
        }
    }
    val reminder = form.reminderDays.wholeNumberOrNull()
    if (reminder == null || reminder !in 0..MEETING_SERIES_REMINDER_MAX) {
        add(MeetingSeriesField.REMINDER_DAYS, MeetingSeriesFieldProblem.REMINDER_RANGE)
    } else if (lead != null && reminder > lead) {
        add(MeetingSeriesField.REMINDER_DAYS, MeetingSeriesFieldProblem.REMINDER_LONGER_THAN_LEAD)
    }
    if (form.location.trim().length >
        MEETING_SERIES_LOCATION_MAX
    ) {
        add(MeetingSeriesField.LOCATION, MeetingSeriesFieldProblem.LOCATION_LENGTH)
    }
    if (form.motionDeadlineDays.isNotBlank()) {
        val motion = form.motionDeadlineDays.wholeNumberOrNull()
        if (motion == null || motion !in 1..MEETING_SERIES_MOTION_DEADLINE_MAX) {
            add(MeetingSeriesField.MOTION_DEADLINE_DAYS, MeetingSeriesFieldProblem.MOTION_DEADLINE_RANGE)
        } else if (lead != null && motion > lead) {
            add(MeetingSeriesField.MOTION_DEADLINE_DAYS, MeetingSeriesFieldProblem.MOTION_DEADLINE_LONGER_THAN_LEAD)
        }
    }
    val buffer = form.autoBufferDays.wholeNumberOrNull()
    if (buffer == null || buffer !in 0..MEETING_SERIES_AUTO_BUFFER_MAX) {
        add(MeetingSeriesField.AUTO_BUFFER_DAYS, MeetingSeriesFieldProblem.AUTO_BUFFER_RANGE)
    } else if (form.autoInvitationEnabled) {
        val notice = if (form.noticeDays.isBlank()) null else form.noticeDays.wholeNumberOrNull()
        if (form.noticeDays.isBlank()) {
            add(MeetingSeriesField.NOTICE_DAYS, MeetingSeriesFieldProblem.AUTO_REQUIRES_NOTICE)
        } else if (notice != null && lead != null && notice + buffer > lead) {
            add(MeetingSeriesField.AUTO_BUFFER_DAYS, MeetingSeriesFieldProblem.AUTO_BUFFER_EXCEEDS_LEAD)
        }
    }
    return errors
}

/**
 * The RPC input for a form that passed [validateMeetingSeriesForm]; `null` when something is still missing (never throws). The rule never
 * carries a COUNT or UNTIL (the end of a series is [MeetingSeriesFormState.endsOn]); a blank notice period is `null`.
 */
internal fun buildMeetingSeriesInput(
    committeeId: String,
    form: MeetingSeriesFormState,
): MeetingSeriesInput? {
    val rule = form.rule ?: return null
    val start = form.dtstart ?: return null
    val lead = form.leadDays.wholeNumberOrNull() ?: return null
    val reminder = form.reminderDays.wholeNumberOrNull() ?: return null
    val notice = if (form.noticeDays.isBlank()) null else form.noticeDays.wholeNumberOrNull() ?: return null
    val motionDeadline = if (form.motionDeadlineDays.isBlank()) null else form.motionDeadlineDays.wholeNumberOrNull() ?: return null
    val buffer = form.autoBufferDays.wholeNumberOrNull() ?: return null
    return MeetingSeriesInput(
        committeeId = committeeId,
        titleTemplate = form.titleTemplate.trim(),
        rule = rule.copy(count = null, until = null),
        dtstart = start,
        endsOn = form.endsOn,
        leadDays = lead,
        noticeDays = notice,
        reminderDays = reminder,
        defaultLocation = form.location.trim().takeIf { it.isNotEmpty() },
        defaultFormat = form.format,
        defaultChairMemberId = form.chairMemberId?.takeIf { it.isNotBlank() },
        defaultMinuteTakerMemberId = form.minuteTakerMemberId?.takeIf { it.isNotBlank() },
        minorityQuorumPercent = form.minorityQuorumPercent,
        minorityDeadlineDays = form.minorityDeadlineDays,
        termElectionLeadDays = form.termElectionLeadDays,
        quorumReliefOnRepeat = form.quorumReliefOnRepeat,
        motionDeadlineDays = motionDeadline,
        autoInvitationEnabled = form.autoInvitationEnabled,
        autoInvitationBufferDays = buffer,
    )
}

/** One editable template item (a row of the list before it is saved). */
internal data class TemplateItemDraft(
    val title: String,
    val description: String = "",
    /** V1.9.386: [AgendaItemKind.OTHER_BUSINESS] is the "Sonstiges" item (always last, the server fixes its title). */
    val kind: AgendaItemKind = AgendaItemKind.REGULAR,
)

/** [items] with the entry at [index] moved by [delta] places (-1 up, +1 down); a move beyond either end changes nothing. */
internal fun <T> moveListItem(
    items: List<T>,
    index: Int,
    delta: Int,
): List<T> {
    val target = index + delta
    if (index !in items.indices || target !in items.indices || delta == 0) return items
    val result = items.toMutableList()
    val moved = result.removeAt(index)
    result.add(target, moved)
    return result
}

/** The list with one more entry, or the unchanged list at the maximum of [MEETING_SERIES_MAX_TEMPLATE_ITEMS]. */
internal fun addTemplateItem(
    items: List<TemplateItemDraft>,
    item: TemplateItemDraft,
): List<TemplateItemDraft> = if (items.size >= MEETING_SERIES_MAX_TEMPLATE_ITEMS) items else items + item

internal fun List<TemplateItemDraft>.toInputs(): List<MeetingSeriesTemplateItemInput> =
    map {
        MeetingSeriesTemplateItemInput(
            title = it.title.trim(),
            description = it.description.trim().takeIf { d -> d.isNotEmpty() },
            kind = it.kind,
        )
    }

/** Whether a template item is acceptable to the server (title 1..300, description at most 4000 characters). */
internal fun isValidTemplateItem(item: TemplateItemDraft): Boolean =
    item.title.trim().length in 1..MEETING_SERIES_TEMPLATE_TITLE_MAX &&
        item.description.trim().length <= MEETING_SERIES_TEMPLATE_DESCRIPTION_MAX

/** The committee id of the `committee=<uuid>` query of the "new series" route, or `null` when it is missing or not UUID-shaped. */
internal fun committeeIdFromQuery(raw: String?): String? = raw?.trim()?.takeIf { looksLikeUuid(it) }

/** Why the switch "automatic dispatch" cannot be turned on, in the order the form names them: the mail is not set up (a) before the notice period is missing (b). */
internal enum class AutoInvitationBlock { MAIL_NOT_READY, NO_NOTICE }

/** `null` = the switch may be used. [ready] is `SessionInfoDto.meetingInvitationMailReady`; [noticeDays] the (valid) value of the notice field. */
internal fun autoInvitationBlock(
    ready: Boolean,
    noticeDays: Int?,
): AutoInvitationBlock? =
    when {
        !ready -> AutoInvitationBlock.MAIL_NOT_READY
        noticeDays == null -> AutoInvitationBlock.NO_NOTICE
        else -> null
    }

/** The day the system dispatches the invitation of the Sitzung at [slot]: [bufferDays] before the notice deadline (`slot - noticeDays`). */
internal fun autoInvitationSendDate(
    slot: LocalDate,
    noticeDays: Int,
    bufferDays: Int,
): LocalDate = slot.minus(noticeDays + bufferDays, DateTimeUnit.DAY)

/**
 * The motion deadline ends after the automatic dispatch (`motionDays < notice + buffer`): a motion filed in the last days is then not yet on the
 * agenda of the invitation. Only a warning, never an error.
 */
internal fun motionDeadlineAfterSend(
    motionDays: Int?,
    noticeDays: Int?,
    buffer: Int,
    auto: Boolean,
): Boolean = auto && motionDays != null && noticeDays != null && motionDays < noticeDays + buffer
