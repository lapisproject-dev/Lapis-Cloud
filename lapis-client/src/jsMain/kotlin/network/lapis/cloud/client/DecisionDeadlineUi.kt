package network.lapis.cloud.client

import io.kvision.core.onClick
import io.kvision.form.check.RadioGroup
import io.kvision.form.check.radioGroup
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.simplePanel
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus

private const val NO_DEADLINE = "none"
private const val CUSTOM_DEADLINE = "custom"
private val PRESET_DAYS = listOf(3, 7, 14)

/** The deadline for a preset: the same wall-clock time [days] days after [now] (organization zone). */
internal fun presetDeadline(
    now: LocalDateTime,
    days: Int,
): LocalDateTime = LocalDateTime(now.date.plus(days, DateTimeUnit.DAY), now.time)

/** V1.9.396 -- the deadline choice of the opening forms: radio group plus an own date and time. Default "no deadline". */
internal class DeadlineChoice(
    private val radio: RadioGroup,
    private val custom: LocalDateTimeFields,
    private val now: () -> LocalDateTime,
) {
    /** `null` = no deadline. */
    fun selected(): LocalDateTime? =
        when (val value = radio.value) {
            null, NO_DEADLINE -> null
            CUSTOM_DEADLINE -> custom.dateTimeOrNull()
            else -> presetDeadline(now = now(), days = value.toInt())
        }

    val isCustomIncomplete: Boolean get() = radio.value == CUSTOM_DEADLINE && custom.dateTimeOrNull() == null

    fun update() = custom.setVisible(radio.value == CUSTOM_DEADLINE)

    fun subscribe() {
        radio.subscribe { update() }
        update()
    }
}

/**
 * [allowNoDeadline] `false` removes "Ohne Frist" (a written resolution always has a deadline); [defaultDays] then preselects a preset and
 * [minimumHours] refuses an own date that is too close. The defaults keep every earlier caller unchanged.
 */
internal fun LapisForm.deadlineChoice(
    now: () -> LocalDateTime = ::organizationNow,
    allowNoDeadline: Boolean = true,
    minimumHours: Int = 0,
    defaultDays: Int? = null,
): DeadlineChoice {
    val options =
        (if (allowNoDeadline) listOf(NO_DEADLINE to gettext("Ohne Frist")) else emptyList()) +
            PRESET_DAYS.map { it.toString() to ngettext("%1 Tag", "%1 Tage", it, it) } +
            (CUSTOM_DEADLINE to gettext("Eigenes Datum"))
    val initial = defaultDays?.toString() ?: NO_DEADLINE
    val radio = panel.radioGroup(options = options, value = initial, label = tr("Frist"))
    register(control = radio, label = tr("Frist"), required = false)
    val custom = localDateTimeFields(label = gettext("Fristende"))
    val choice = DeadlineChoice(radio = radio, custom = custom, now = now)
    crossFieldRule(focusOn = radio) {
        val selected = choice.selected()
        when {
            choice.isCustomIncomplete -> FieldCheck.Invalid(gettext("Bitte Datum und Uhrzeit der Frist angeben."))
            minimumHours > 0 && selected != null && selected < hoursAfter(now(), minimumHours) ->
                FieldCheck.Invalid(gettext("Die Frist muss mindestens %1 Stunden in der Zukunft liegen.", minimumHours))
            else -> FieldCheck.Ok
        }
    }
    choice.subscribe()
    return choice
}

/** Wall-clock [hours] after [now] (no zone arithmetic: the server decides exactly). */
private fun hoursAfter(
    now: LocalDateTime,
    hours: Int,
): LocalDateTime {
    val total = now.hour + hours
    return LocalDateTime(now.date.plus(total / HOURS_PER_DAY, DateTimeUnit.DAY), LocalTime(total % HOURS_PER_DAY, now.minute))
}

private const val HOURS_PER_DAY = 24

/** "Frist: 3.1.2027, 18:00 (noch 5 Tage)", static: no ticking countdown. */
internal fun deadlineText(
    closesAt: LocalDateTime,
    now: LocalDateTime = organizationNow(),
): String {
    val days = now.date.daysUntil(closesAt.date)
    val rest =
        when {
            closesAt <= now -> gettext("abgelaufen")
            days == 0 -> gettext("endet heute")
            else -> ngettext("noch %1 Tag", "noch %1 Tage", days, days)
        }
    return gettext("Frist: %1 (%2)", formatDateTime(closesAt), rest)
}

internal fun renderDeadlineLine(
    panel: SimplePanel,
    closesAt: LocalDateTime?,
) {
    if (closesAt == null) return
    panel.div(deadlineText(closesAt)) { addCssClasses("text-muted small") }
}

/**
 * Sets or prolongs a deadline (for those who may close the decision; the server checks the rules). [save] returns whether it worked.
 */
internal fun renderDeadlineEditor(
    panel: SimplePanel,
    closesAt: LocalDateTime?,
    save: suspend (LocalDateTime) -> Boolean,
    onChanged: () -> Unit,
) {
    val label = if (closesAt == null) tr("Frist setzen") else tr("Frist verlängern")
    val holder = panel.simplePanel()
    val openButton: Button = holder.actionButton(ActionIcon.APPROVE, label, style = ButtonStyle.OUTLINESECONDARY)
    openButton.onClick {
        openButton.hide()
        val form = holder.lapisForm()
        val field = form.localDateTimeFields(label = gettext("Neues Fristende"), value = closesAt, required = true)
        val saveButton = newActionButton(ActionIcon.SAVE, tr("Speichern"), style = ButtonStyle.PRIMARY)
        form.buttons(primary = saveButton)
        saveButton.onClick {
            form.submit(saveButton) {
                val value = field.dateTimeOrNull() ?: return@submit
                if (save(value)) {
                    notifySuccess(tr("Die Frist wurde gespeichert."))
                    onChanged()
                }
            }
        }
    }
}
