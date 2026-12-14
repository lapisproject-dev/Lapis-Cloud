package network.lapis.cloud.server.governance.series

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus
import network.lapis.cloud.server.events.series.RecurrenceExpander
import network.lapis.cloud.server.events.series.RecurrenceRuleBuilder
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.rpc.BadRequestException
import java.time.ZoneId

/**
 * V1.9.372 -- the rule of a meeting series. The stored `rrule` is the rule BODY: the whitelisted RRULE WITHOUT COUNT/UNTIL (the end of a series is
 * `ends_on`). [RecurrenceRuleBuilder.parseWhitelisted] insists on exactly one bound, so every use appends a temporary UNTIL first. Pure, no DB.
 *
 * Known limits (documented): a MONTHLY rule on day 31 skips the shorter months (RFC 5545); [RecurrenceExpander.expandFrom] counts at most 1000
 * occurrences from the phase seed (WEEKLY: about 19 years -- a rule update sets a new `dtstart`, which is the new seed).
 */
internal object MeetingSeriesRule {
    private val BOUND = Regex(";(COUNT|UNTIL)=[^;]+")

    /** Validates [rule] against [dtstart]/[zone] and returns the rule body. Throws [BadRequestException]. */
    fun validate(
        rule: RecurrenceRuleInput,
        dtstart: LocalDateTime,
        zone: ZoneId,
    ): String {
        if (rule.count != null || rule.until != null) {
            throw BadRequestException("Das Ende einer Reihe wird über das Enddatum gesetzt.")
        }
        // A temporary bound of 12 months only serves the structural check (DST gap, whitelist, INTERVAL, DTSTART is an occurrence).
        val bounded = rule.copy(until = dtstart.date.plus(12, DateTimeUnit.MONTH))
        return when (val result = RecurrenceRuleBuilder.build(rule = bounded, dtstart = dtstart, zone = zone)) {
            is RecurrenceRuleBuilder.Result.Ok -> BOUND.replace(result.rrule, "")
            is RecurrenceRuleBuilder.Result.Invalid -> throw BadRequestException(result.messages.joinToString(" "))
        }
    }

    /**
     * The first slot after [after] whose date is not before [today] (missed slots are never made up), searched up to [horizonDays] after today.
     * `null` when the rule has no such slot. [body] is re-validated by the whitelist; a tampered value throws [BadRequestException].
     */
    fun nextSlot(
        body: String,
        dtstart: LocalDateTime,
        zone: ZoneId,
        after: LocalDateTime,
        today: LocalDate,
        horizonDays: Int,
    ): LocalDateTime? {
        val until = today.plus(horizonDays, DateTimeUnit.DAY)
        val bounded = RecurrenceRuleBuilder.withUntil(rrule = body, untilDate = until, zone = zone)
        return RecurrenceExpander
            .expandFrom(rrule = bounded, phaseSeed = dtstart, zone = zone, after = after, untilInclusive = until)
            .firstOrNull { it.date >= today }
    }

    /** The rule of the DTO: [body] read back through the whitelist (with a dummy bound), without the bound. */
    fun readBack(body: String): RecurrenceRuleInput =
        RecurrenceRuleBuilder.parseWhitelisted("$body;COUNT=1").copy(count = null, until = null)

    /**
     * The smallest distance in days between two consecutive slots of [body], measured over the first [samples] slots from [dtstart] (the slot
     * pattern of every supported rule repeats within that window). `null` when the rule has fewer than two slots. The planner creates the next
     * Sitzung only after the previous one is HELD or CANCELLED, i.e. at the earliest on the day of the previous slot -- a notice period longer than
     * this gap can therefore never be met.
     */
    fun minGapDays(
        body: String,
        dtstart: LocalDateTime,
        zone: ZoneId,
        samples: Int = 24,
    ): Int? {
        var previous = dtstart
        var min: Int? = null
        repeat(samples) {
            val next =
                nextSlot(
                    body = body,
                    dtstart = dtstart,
                    zone = zone,
                    after = previous,
                    today = dtstart.date,
                    horizonDays = 800,
                ) ?: return min
            val gap = previous.date.daysUntil(next.date)
            if (min == null || gap < min!!) min = gap
            previous = next
        }
        return min
    }
}
