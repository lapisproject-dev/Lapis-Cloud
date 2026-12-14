package network.lapis.cloud.client

import io.kvision.form.select.select
import io.kvision.form.text.text
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday

/*
 * V1.9.373 -- the rhythm picker of a meeting series ("Turnus"). A close sibling of the recurrence editor of the Veranstaltungen
 * (`EventSeriesEditor.kt`), deliberately a SMALLER, separate widget instead of a refactor of that one: a series has no COUNT/UNTIL (the end is
 * the series' end date; the server refuses a bounded rule), no end-type selector, no server preview call and no "Täglich" preset. The pure part
 * ([SeriesRhythm], [seriesPresetRule], [seriesPresetOf], [seriesCustomRule]) is DOM-free and unit-tested; the widget only wires it to controls.
 * The weekday/ordinal helpers are shared with the event editor (made `internal` there), so both name a Wochentag the same way.
 */

/** The offered rhythms; [CUSTOM] opens the free editor. */
internal enum class SeriesRhythm { WEEKLY, BIWEEKLY, MONTHLY_WEEKDAY, YEARLY, CUSTOM }

internal enum class SeriesMonthlyVariant { ON_DAY, ON_WEEKDAY }

/** The rule of a preset for the day [start]; `null` for [SeriesRhythm.CUSTOM]. Never carries a COUNT or UNTIL. */
internal fun seriesPresetRule(
    rhythm: SeriesRhythm,
    start: LocalDate,
): RecurrenceRuleInput? {
    val weekday = start.dayOfWeek.toRecurrenceWeekday()
    return when (rhythm) {
        SeriesRhythm.WEEKLY -> RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = setOf(weekday))
        SeriesRhythm.BIWEEKLY -> RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, interval = 2, byWeekdays = setOf(weekday))
        SeriesRhythm.MONTHLY_WEEKDAY ->
            RecurrenceRuleInput(frequency = RecurrenceFrequency.MONTHLY, byMonthlyWeekday = monthlyWeekdayRuleFor(start))
        SeriesRhythm.YEARLY -> RecurrenceRuleInput(frequency = RecurrenceFrequency.YEARLY)
        SeriesRhythm.CUSTOM -> null
    }
}

/** The preset that produces exactly [rule] for [start], or [SeriesRhythm.CUSTOM]. */
internal fun seriesPresetOf(
    rule: RecurrenceRuleInput,
    start: LocalDate,
): SeriesRhythm =
    SeriesRhythm.entries.firstOrNull { it != SeriesRhythm.CUSTOM && seriesPresetRule(it, start) == rule.copy(count = null, until = null) }
        ?: SeriesRhythm.CUSTOM

/**
 * The rule of the free editor. A WEEKLY rule always contains the weekday of [start] (the server refuses a rule whose start is no occurrence);
 * [interval] is clamped to 1..[CLIENT_MAX_INTERVAL]; the monthly variant decides between "am n-ten Tag" and "am n-ten Wochentag".
 */
internal fun seriesCustomRule(
    frequency: RecurrenceFrequency,
    interval: Int,
    weekdays: Set<RecurrenceWeekday>,
    variant: SeriesMonthlyVariant,
    start: LocalDate,
): RecurrenceRuleInput {
    val clamped = interval.coerceIn(1, CLIENT_MAX_INTERVAL)
    return when (frequency) {
        RecurrenceFrequency.WEEKLY ->
            RecurrenceRuleInput(
                frequency = frequency,
                interval = clamped,
                byWeekdays = weekdays + start.dayOfWeek.toRecurrenceWeekday(),
            )
        RecurrenceFrequency.MONTHLY ->
            if (variant == SeriesMonthlyVariant.ON_DAY) {
                RecurrenceRuleInput(frequency = frequency, interval = clamped, byMonthDay = start.dayOfMonth)
            } else {
                RecurrenceRuleInput(frequency = frequency, interval = clamped, byMonthlyWeekday = monthlyWeekdayRuleFor(start))
            }
        RecurrenceFrequency.DAILY, RecurrenceFrequency.YEARLY -> RecurrenceRuleInput(frequency = frequency, interval = clamped)
    }
}

/** Handle the series form reads at submit time. */
internal class MeetingSeriesRulePicker(
    private val rule: () -> RecurrenceRuleInput?,
    private val fingerprint: () -> String,
) {
    /** `null` while there is no start date or the interval is no whole number. */
    fun currentRule(): RecurrenceRuleInput? = rule()

    /** One string over every control (equality only, for the form's leave-guard); never rendered or logged. */
    fun stateFingerprint(): String = fingerprint()
}

/**
 * Builds the rhythm picker into [root]. [startProvider] gives the first date (null while not entered), [subscribeStart] registers a callback for
 * every change of it. Without a start the select is disabled with the hint "Wählen Sie zuerst den ersten Termin.". [initial] pre-selects an
 * existing rule (a preset when it is one, else the free editor). The line under the select is an `aria-live="polite"` region naming the
 * chosen rhythm.
 */
internal fun renderMeetingSeriesRulePicker(
    root: SimplePanel,
    startProvider: () -> LocalDateTime?,
    subscribeStart: (() -> Unit) -> Unit,
    initial: RecurrenceRuleInput?,
): MeetingSeriesRulePicker {
    val host = root.vPanel(spacing = 6)
    val rhythmSelect = host.select(options = emptyList(), label = tr("Turnus"))
    rhythmSelect.setAttribute("aria-describedby", "lapis-series-rhythm-live")
    val startHint = host.div(tr("Wählen Sie zuerst den ersten Termin.")) { addCssClasses("text-muted small") }
    val live =
        host.div {
            addCssClasses("small fw-bold")
            setAttribute("id", "lapis-series-rhythm-live")
            setAttribute("aria-live", "polite")
        }
    val customPanel = host.vPanel(spacing = 6) { hide() }
    val customRow = customPanel.lapisToolbar()
    val frequencySelect =
        customRow.select(
            options =
                listOf(
                    RecurrenceFrequency.DAILY.name to tr("Tag(e)"),
                    RecurrenceFrequency.WEEKLY.name to tr("Woche(n)"),
                    RecurrenceFrequency.MONTHLY.name to tr("Monat(e)"),
                    RecurrenceFrequency.YEARLY.name to tr("Jahr(e)"),
                ),
            value = RecurrenceFrequency.WEEKLY.name,
            label = tr("Alle …"),
        )
    val intervalInput = customRow.text(label = tr("Intervall")).apply { value = "1" }
    customPanel.div(gettext("Intervall: 1 bis %1.", CLIENT_MAX_INTERVAL)) { addCssClasses("text-muted small") }
    val weekdayHolder = customPanel.vPanel(spacing = 4) { hide() }
    val weekdayChips = mutableMapOf<RecurrenceWeekday, Button>()
    val selectedExtraWeekdays = mutableSetOf<RecurrenceWeekday>()
    val monthlyHolder = customPanel.vPanel(spacing = 4) { hide() }
    val monthlySelect =
        monthlyHolder.select(
            options =
                listOf(
                    SeriesMonthlyVariant.ON_DAY.name to tr("Am gleichen Tag im Monat"),
                    SeriesMonthlyVariant.ON_WEEKDAY.name to tr("Am gleichen Wochentag im Monat"),
                ),
            value = SeriesMonthlyVariant.ON_DAY.name,
            label = tr("Monatliche Variante"),
        )

    fun startDate(): LocalDate? = startProvider()?.date

    fun currentRhythm(): SeriesRhythm = SeriesRhythm.entries.firstOrNull { it.name == rhythmSelect.value } ?: SeriesRhythm.CUSTOM

    fun currentFrequency(): RecurrenceFrequency =
        RecurrenceFrequency.entries.firstOrNull { it.name == frequencySelect.value } ?: RecurrenceFrequency.WEEKLY

    fun currentVariant(): SeriesMonthlyVariant =
        SeriesMonthlyVariant.entries.firstOrNull { it.name == monthlySelect.value } ?: SeriesMonthlyVariant.ON_DAY

    fun currentRule(): RecurrenceRuleInput? {
        val start = startDate() ?: return null
        val rhythm = currentRhythm()
        if (rhythm != SeriesRhythm.CUSTOM) return seriesPresetRule(rhythm, start)
        val interval = intervalInput.value?.trim()?.toIntOrNull() ?: return null
        return seriesCustomRule(currentFrequency(), interval, selectedExtraWeekdays, currentVariant(), start)
    }

    fun rhythmLabel(
        rhythm: SeriesRhythm,
        start: LocalDate,
    ): String =
        when (rhythm) {
            SeriesRhythm.WEEKLY -> gettext("Wöchentlich am %1", recurrenceWeekdayLabel(start.dayOfWeek.toRecurrenceWeekday()))
            SeriesRhythm.BIWEEKLY -> gettext("Alle 2 Wochen am %1", recurrenceWeekdayLabel(start.dayOfWeek.toRecurrenceWeekday()))
            SeriesRhythm.MONTHLY_WEEKDAY -> monthlyPresetLabel(start)
            SeriesRhythm.YEARLY -> gettext("Jährlich am %1", formatDayMonth(start))
            SeriesRhythm.CUSTOM -> tr("Benutzerdefiniert…")
        }

    fun summaryOfCustom(): String {
        val interval = intervalInput.value?.trim()?.toIntOrNull() ?: return tr("Bitte geben Sie ein Intervall an.")
        val unit =
            when (currentFrequency()) {
                RecurrenceFrequency.DAILY -> tr("Tag(e)")
                RecurrenceFrequency.WEEKLY -> tr("Woche(n)")
                RecurrenceFrequency.MONTHLY -> tr("Monat(e)")
                RecurrenceFrequency.YEARLY -> tr("Jahr(e)")
            }
        return gettext("Benutzerdefiniert: alle %1 %2", interval.coerceIn(1, CLIENT_MAX_INTERVAL), unit)
    }

    fun refreshLive() {
        val start = startDate()
        live.content =
            when {
                start == null -> ""
                currentRhythm() == SeriesRhythm.CUSTOM -> summaryOfCustom()
                else -> rhythmLabel(currentRhythm(), start)
            }
    }

    fun rebuildWeekdayChips() {
        weekdayHolder.removeAll()
        weekdayChips.clear()
        val startWeekday = startDate()?.dayOfWeek?.toRecurrenceWeekday()
        val row = weekdayHolder.hPanel(spacing = 4) { addCssClasses("flex-wrap") }
        row.div(tr("Wochentage:")) { addCssClasses("me-2 align-self-center") }
        for (weekday in RecurrenceWeekday.entries) {
            val isStartDay = weekday == startWeekday
            val chip =
                row.button(
                    recurrenceWeekdayShortLabel(weekday),
                    style = if (isStartDay || weekday in selectedExtraWeekdays) ButtonStyle.PRIMARY else ButtonStyle.OUTLINESECONDARY,
                ) { addCssClass("btn-sm") }
            chip.setAttribute("aria-pressed", (isStartDay || weekday in selectedExtraWeekdays).toString())
            if (isStartDay) {
                // The weekday of the first date stays chosen: a weekly rule without it is refused (the start must be an occurrence).
                chip.disabled = true
            } else {
                chip.onClick {
                    if (weekday in selectedExtraWeekdays) selectedExtraWeekdays.remove(weekday) else selectedExtraWeekdays.add(weekday)
                    val on = weekday in selectedExtraWeekdays
                    chip.style = if (on) ButtonStyle.PRIMARY else ButtonStyle.OUTLINESECONDARY
                    chip.setAttribute("aria-pressed", on.toString())
                    refreshLive()
                }
            }
            weekdayChips[weekday] = chip
        }
    }

    fun refreshCustomVisibility() {
        val frequency = currentFrequency()
        weekdayHolder.visible = frequency == RecurrenceFrequency.WEEKLY
        monthlyHolder.visible = frequency == RecurrenceFrequency.MONTHLY
        if (frequency == RecurrenceFrequency.WEEKLY) rebuildWeekdayChips()
    }

    // While no start date is set the select only holds a disabled placeholder; the rhythm wanted meanwhile waits here.
    var pendingRhythm = SeriesRhythm.WEEKLY

    fun refreshOptions(preferred: SeriesRhythm? = null) {
        val start = startDate()
        val previous = preferred ?: if (rhythmSelect.disabled) pendingRhythm else currentRhythm()
        if (start == null) {
            pendingRhythm = preferred ?: pendingRhythm
            rhythmSelect.options = listOf(SeriesRhythm.CUSTOM.name to tr("Benutzerdefiniert…"))
            rhythmSelect.value = SeriesRhythm.CUSTOM.name
            rhythmSelect.disabled = true
            startHint.visible = true
            customPanel.hide()
            live.content = ""
            return
        }
        rhythmSelect.disabled = false
        startHint.visible = false
        val options = SeriesRhythm.entries.map { it.name to rhythmLabel(it, start) }
        rhythmSelect.options = options
        rhythmSelect.value = previous.name
        customPanel.visible = currentRhythm() == SeriesRhythm.CUSTOM
        if (currentRhythm() == SeriesRhythm.CUSTOM) refreshCustomVisibility()
        refreshLive()
    }

    live.content = ""

    fun fingerprint(): String =
        listOf(
            rhythmSelect.value.orEmpty(),
            frequencySelect.value.orEmpty(),
            intervalInput.value.orEmpty(),
            selectedExtraWeekdays.map { it.name }.sorted().joinToString(","),
            monthlySelect.value.orEmpty(),
        ).joinToString("\u0001")

    rhythmSelect.subscribe {
        customPanel.visible = currentRhythm() == SeriesRhythm.CUSTOM
        if (currentRhythm() == SeriesRhythm.CUSTOM) refreshCustomVisibility()
        refreshLive()
    }
    frequencySelect.subscribe {
        refreshCustomVisibility()
        refreshLive()
    }
    monthlySelect.subscribe { refreshLive() }
    intervalInput.subscribe { refreshLive() }
    subscribeStart { refreshOptions() }

    // Pre-selection of an existing rule: a preset when it is one, otherwise the free editor with the stored values.
    val start = startDate()
    if (initial != null && start != null) {
        val preset = seriesPresetOf(initial, start)
        if (preset == SeriesRhythm.CUSTOM) {
            frequencySelect.value = initial.frequency.name
            intervalInput.value = initial.interval.toString()
            selectedExtraWeekdays.addAll(initial.byWeekdays - start.dayOfWeek.toRecurrenceWeekday())
            monthlySelect.value =
                (if (initial.byMonthlyWeekday != null) SeriesMonthlyVariant.ON_WEEKDAY else SeriesMonthlyVariant.ON_DAY).name
        }
        refreshOptions(preferred = preset)
    } else {
        refreshOptions(preferred = SeriesRhythm.WEEKLY)
    }
    return MeetingSeriesRulePicker(rule = ::currentRule, fingerprint = ::fingerprint)
}
