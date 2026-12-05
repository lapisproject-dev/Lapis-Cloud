package network.lapis.cloud.server.events.series

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.plus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.SeriesExtensionCandidateDto
import network.lapis.cloud.shared.domain.SeriesExtensionInput
import network.lapis.cloud.shared.domain.SeriesExtensionMode
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.rpc.BadRequestException
import org.jetbrains.exposed.v1.core.ResultRow
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDateTime as JavaLocalDateTime

/**
 * V1.9.356 -- "extend the series". Pure computation over a loaded line; the writes happen in `EventService.extendSeries` through the stores.
 * See docs/architecture/event-series.adoc "Extending a series" for the segment rule: the youngest segment's rule gets a later UNTIL only while
 * [RecurrenceExpander] (24 months from DTSTART, at most 104 occurrences) still sees every new date; otherwise a new segment is appended.
 * [RecurrenceExpander] cuts off silently behind its horizon, so raising UNTIL blindly would lose dates.
 */
internal object EventSeriesExtension {
    data class NewSegment(
        val rrule: String,
        val dtstart: LocalDateTime,
    )

    data class ExtensionPlan(
        val target: EventSeriesLineage.Segment,
        val template: ResultRow,
        val inPlaceRrule: String?,
        val newSegment: NewSegment?,
        val toCreate: List<LocalDateTime>,
        val rejected: List<SeriesExtensionCandidateDto>,
        val futureCountAfter: Int,
    )

    /** The latest regular (not changed, not cancelled) occurrence of the line -- the copy template; `null` if there is none. */
    fun templateOf(rows: List<ResultRow>): ResultRow? =
        rows
            .filter { !it[EventTable.seriesDetached] && it[EventTable.status] != EventStatus.CANCELLED }
            .maxByOrNull { it[EventTable.seriesOriginalStart] ?: it[EventTable.startsAt] }

    fun durationOf(template: ResultRow): Int =
        Duration
            .between(template[EventTable.startsAt].toJavaLocalDateTime(), template[EventTable.endsAt].toJavaLocalDateTime())
            .toMinutes()
            .toInt()

    fun horizonDate(orgToday: LocalDate): LocalDate = orgToday.plus(DatePeriod(months = EventSeriesLimits.MAX_HORIZON_MONTHS))

    /** Every occurrence the line already knows (rule dates and additional dates, with or without a row). */
    fun knownOccurrences(lineage: EventSeriesLineage.Lineage): Set<LocalDateTime> =
        lineage.segments.flatMapTo(LinkedHashSet()) { EventSeriesLineage.occurrencesOf(it) }

    fun plan(
        lineage: EventSeriesLineage.Lineage,
        rows: List<ResultRow>,
        input: SeriesExtensionInput,
        wallNow: LocalDateTime,
        orgToday: LocalDate,
    ): ExtensionPlan {
        val template = templateOf(rows) ?: throw BadRequestException("Kein regulärer Termin als Vorlage vorhanden.")
        val target = EventSeriesLineage.youngestSegment(lineage)
        val known = knownOccurrences(lineage)
        val last = known.max()
        val rowStarts = rows.mapNotNullTo(HashSet()) { it[EventTable.seriesOriginalStart] }
        val maxDate = horizonDate(orgToday)
        val duration = durationOf(template)

        val rejected = mutableListOf<SeriesExtensionCandidateDto>()
        var inPlaceRrule: String? = null
        var newSegment: NewSegment? = null
        val toCreate: List<LocalDateTime>

        when (input.mode) {
            SeriesExtensionMode.UNTIL_DATE -> {
                val until = input.untilDate ?: throw BadRequestException("Bitte ein Enddatum angeben.")
                if (until <= last.date || until <= orgToday) {
                    throw BadRequestException("Das Enddatum muss nach dem letzten vorhandenen Termin liegen.")
                }
                if (until > maxDate) {
                    throw BadRequestException(
                        "Enddatum darf höchstens ${EventSeriesLimits.MAX_HORIZON_MONTHS} Monate ab heute liegen.",
                    )
                }
                val ruleDates = EventSeriesLineage.ruleOccurrencesOf(target)
                val seed = ruleDates.lastOrNull() ?: target.dtstart
                val candidates =
                    RecurrenceExpander.expandFrom(
                        rrule = target.rrule,
                        phaseSeed = seed,
                        zone = target.zone,
                        after = last,
                        untilInclusive = until,
                    )
                toCreate = candidates.filter { it > wallNow }
                if (toCreate.isNotEmpty()) {
                    inPlaceRrule = inPlaceRule(target = target, until = until, ruleDates = ruleDates, last = last, expected = candidates)
                    if (inPlaceRrule == null) newSegment = newSegmentFor(target = target, until = until, expected = toCreate)
                }
            }
            SeriesExtensionMode.EXTRA_DATES -> {
                val dates = input.extraDates
                if (dates.isEmpty() || dates.size > EventSeriesLimits.MAX_EXTRA_DATES_PER_REQUEST) {
                    throw BadRequestException("Bitte 1 bis ${EventSeriesLimits.MAX_EXTRA_DATES_PER_REQUEST} Termine angeben.")
                }
                if (dates.toSet().size != dates.size) throw BadRequestException("Jedes Datum darf nur einmal vorkommen.")
                val time = template[EventTable.startsAt].time
                val accepted = mutableListOf<LocalDateTime>()
                for (date in dates.sorted()) {
                    if (date <= orgToday || date > maxDate) {
                        throw BadRequestException(
                            "Zusätzliche Termine müssen in der Zukunft und höchstens " +
                                "${EventSeriesLimits.MAX_HORIZON_MONTHS} Monate entfernt liegen.",
                        )
                    }
                    val start = LocalDateTime(date, time)
                    if (target.zone.rules
                            .getValidOffsets(start.toJavaLocalDateTime())
                            .isEmpty()
                    ) {
                        throw BadRequestException("Die Uhrzeit existiert an diesem Tag nicht (Zeitumstellung).")
                    }
                    if (start in known) {
                        val reason = if (start in rowStarts) SeriesSkipReason.ALREADY_EXISTS else SeriesSkipReason.DATE_EXCLUDED
                        rejected += candidate(start = start, durationMinutes = duration, reason = reason)
                    } else {
                        accepted += start
                    }
                }
                toCreate = accepted
            }
        }

        val future = rows.count { it[EventTable.startsAt] >= wallNow }
        val after = future + toCreate.size
        if (after > EventSeriesLimits.MAX_INSTANCES_PER_SERIES) {
            throw BadRequestException(
                "Eine Serie darf höchstens ${EventSeriesLimits.MAX_INSTANCES_PER_SERIES} künftige Termine haben (es wären $after).",
            )
        }
        return ExtensionPlan(
            target = target,
            template = template,
            inPlaceRrule = inPlaceRrule,
            newSegment = newSegment,
            toCreate = toCreate,
            rejected = rejected,
            futureCountAfter = after,
        )
    }

    fun candidate(
        start: LocalDateTime,
        durationMinutes: Int,
        reason: SeriesSkipReason?,
    ): SeriesExtensionCandidateDto =
        SeriesExtensionCandidateDto(startsAt = start, endsAt = plusMinutes(start = start, minutes = durationMinutes), skipReason = reason)

    fun plusMinutes(
        start: LocalDateTime,
        minutes: Int,
    ): LocalDateTime = start.toJavaLocalDateTime().plusMinutes(minutes.toLong()).toKotlinLocalDateTime()

    /** The target's rule with a later UNTIL, only if the bounded expansion yields exactly the old dates plus [expected]; else `null`. */
    private fun inPlaceRule(
        target: EventSeriesLineage.Segment,
        until: LocalDate,
        ruleDates: List<LocalDateTime>,
        last: LocalDateTime,
        expected: List<LocalDateTime>,
    ): String? {
        if (ruleDates.isEmpty() || ruleDates.last() != last) return null
        val horizon: JavaLocalDateTime =
            target.dtstart.toJavaLocalDateTime().plusMonths(EventSeriesLimits.MAX_HORIZON_MONTHS.toLong())
        if (!until
                .toJavaLocalDate()
                .plusDays(1)
                .atStartOfDay()
                .isBefore(horizon)
        ) {
            return null
        }
        val rrule = RecurrenceRuleBuilder.withUntil(rrule = target.rrule, untilDate = until, zone = target.zone)
        val expanded =
            try {
                RecurrenceExpander.expand(rrule = rrule, dtstart = target.dtstart, zone = target.zone)
            } catch (e: TooManyOccurrencesException) {
                return null
            }
        return rrule.takeIf { expanded == ruleDates + expected }
    }

    private fun newSegmentFor(
        target: EventSeriesLineage.Segment,
        until: LocalDate,
        expected: List<LocalDateTime>,
    ): NewSegment {
        val dtstart = expected.first()
        val rrule = RecurrenceRuleBuilder.withUntil(rrule = target.rrule, untilDate = until, zone = target.zone)
        val expanded =
            try {
                RecurrenceExpander.expand(rrule = rrule, dtstart = dtstart, zone = target.zone)
            } catch (e: TooManyOccurrencesException) {
                throw BadRequestException(e.message ?: "Zu viele Termine.")
            }
        if (expanded != expected) {
            throw BadRequestException("Die Wiederholungsregel lässt sich nicht fortsetzen. Bitte einzelne Termine hinzufügen.")
        }
        return NewSegment(rrule = rrule, dtstart = dtstart)
    }

    /** SHA-256 (a new instance per call) over the state of the line and the normalised input: a changed series invalidates a preview. */
    fun token(
        lineage: EventSeriesLineage.Lineage,
        rows: List<ResultRow>,
        input: SeriesExtensionInput,
        orgToday: LocalDate,
    ): String {
        val text = StringBuilder()
        lineage.segments.sortedBy { it.id.toString() }.forEach { s ->
            text
                .append("S|")
                .append(s.id)
                .append('|')
                .append(s.rrule)
                .append('|')
                .append(s.dtstart)
            s.extraDates.sorted().forEach { text.append('|').append(it) }
            text.append('\n')
        }
        rows.mapNotNull { it[EventTable.seriesOriginalStart] }.sorted().forEach { text.append("R|").append(it).append('\n') }
        text
            .append("I|")
            .append(input.mode)
            .append('|')
            .append(input.untilDate)
        input.extraDates.sorted().forEach { text.append('|').append(it) }
        text.append("\nT|").append(orgToday)
        return MessageDigest
            .getInstance("SHA-256")
            .digest(text.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun tokensMatch(
        a: String,
        b: String,
    ): Boolean = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    /** The first day a date of each mode may be chosen. */
    fun minDate(
        lineage: EventSeriesLineage.Lineage,
        mode: SeriesExtensionMode,
        orgToday: LocalDate,
    ): LocalDate {
        val last = knownOccurrences(lineage).maxOrNull()?.date
        val base = if (mode == SeriesExtensionMode.UNTIL_DATE && last != null && last > orgToday) last else orgToday
        return base.toJavaLocalDate().plusDays(1).toKotlinLocalDate()
    }
}
