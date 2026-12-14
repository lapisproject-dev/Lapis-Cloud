package network.lapis.cloud.server.governance.series

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import network.lapis.cloud.shared.domain.MonthlyWeekdayRule
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import network.lapis.cloud.shared.rpc.BadRequestException
import java.time.ZoneId

/** V1.9.372 -- the pure rule helper: validation, rule body, next slot (DST, month length, year change, leap day, long standstill). */
class MeetingSeriesRuleTest :
    FunSpec({
        val berlin = ZoneId.of("Europe/Berlin")

        fun weekly(vararg days: RecurrenceWeekday) = RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = days.toSet())

        fun monthlyDay(day: Int) = RecurrenceRuleInput(frequency = RecurrenceFrequency.MONTHLY, byMonthDay = day)

        fun slot(
            body: String,
            dtstart: LocalDateTime,
            after: LocalDateTime,
            today: LocalDate,
            horizon: Int = 600,
        ) = MeetingSeriesRule.nextSlot(body = body, dtstart = dtstart, zone = berlin, after = after, today = today, horizonDays = horizon)

        test("validate returns the rule body without any bound") {
            val body =
                MeetingSeriesRule.validate(
                    rule = weekly(RecurrenceWeekday.TU),
                    dtstart = LocalDateTime(2027, 1, 5, 19, 0),
                    zone = berlin,
                )
            body shouldBe "FREQ=WEEKLY;INTERVAL=1;BYDAY=TU"
        }

        test("validate refuses COUNT and UNTIL: the end of a series is its end date") {
            val withCount = weekly(RecurrenceWeekday.TU).copy(count = 5)
            val withUntil = weekly(RecurrenceWeekday.TU).copy(until = LocalDate(2028, 1, 1))
            shouldThrow<BadRequestException> {
                MeetingSeriesRule.validate(
                    rule = withCount,
                    dtstart = LocalDateTime(2027, 1, 5, 19, 0),
                    zone = berlin,
                )
            }.message shouldContain "Enddatum"
            shouldThrow<BadRequestException> {
                MeetingSeriesRule.validate(
                    rule = withUntil,
                    dtstart = LocalDateTime(2027, 1, 5, 19, 0),
                    zone = berlin,
                )
            }
        }

        test("validate refuses a start that is not an occurrence of the rule and a start inside the DST gap") {
            // 2027-01-04 is a Monday, the rule says Tuesday
            shouldThrow<BadRequestException> {
                MeetingSeriesRule.validate(
                    rule = weekly(RecurrenceWeekday.TU),
                    dtstart = LocalDateTime(2027, 1, 4, 19, 0),
                    zone = berlin,
                )
            }
            // 2027-03-28 02:30 does not exist in Europe/Berlin
            shouldThrow<BadRequestException> {
                MeetingSeriesRule.validate(rule = monthlyDay(28), dtstart = LocalDateTime(2027, 3, 28, 2, 30), zone = berlin)
            }
        }

        test("a plain weekly rule is accepted (not rejected as 'too many occurrences')") {
            MeetingSeriesRule.validate(
                rule = weekly(RecurrenceWeekday.MO),
                dtstart = LocalDateTime(2027, 1, 4, 19, 0),
                zone = berlin,
            ) shouldBe
                "FREQ=WEEKLY;INTERVAL=1;BYDAY=MO"
        }

        test("readBack returns the rule without a bound") {
            val rule = MeetingSeriesRule.readBack("FREQ=MONTHLY;INTERVAL=1;BYMONTHDAY=5")
            rule.frequency shouldBe RecurrenceFrequency.MONTHLY
            rule.byMonthDay shouldBe 5
            rule.count shouldBe null
            rule.until shouldBe null
        }

        test("tampered rule body is refused by the whitelist") {
            shouldThrow<BadRequestException> {
                slot(
                    "FREQ=WEEKLY;INTERVAL=1;BYDAY=TU;BYHOUR=3",
                    LocalDateTime(2027, 1, 5, 19, 0),
                    LocalDateTime(2027, 1, 1, 0, 0),
                    LocalDate(2027, 1, 1),
                )
            }
        }

        test("weekly 19:00 stays 19:00 across the spring and the autumn clock change") {
            val body = "FREQ=WEEKLY;INTERVAL=1;BYDAY=SU"
            val start = LocalDateTime(2027, 3, 21, 19, 0) // Sunday before the change on 2027-03-28
            val first = slot(body, start, start.minusMinute(), LocalDate(2027, 3, 22))
            first shouldBe LocalDateTime(2027, 3, 28, 19, 0)
            slot(body, start, LocalDateTime(2027, 10, 24, 19, 0), LocalDate(2027, 10, 25)) shouldBe LocalDateTime(2027, 10, 31, 19, 0)
        }

        test("day 31 skips the shorter months (RFC 5545) and nothing is made up") {
            val body = "FREQ=MONTHLY;INTERVAL=1;BYMONTHDAY=31"
            val start = LocalDateTime(2027, 1, 31, 19, 0)
            slot(body, start, LocalDateTime(2027, 1, 31, 19, 0), LocalDate(2027, 2, 1)) shouldBe LocalDateTime(2027, 3, 31, 19, 0)
            slot(body, start, LocalDateTime(2027, 3, 31, 19, 0), LocalDate(2027, 4, 1)) shouldBe LocalDateTime(2027, 5, 31, 19, 0)
        }

        test("year change: the slot of 5 January is found from December") {
            val body = "FREQ=MONTHLY;INTERVAL=1;BYMONTHDAY=5"
            val start = LocalDateTime(2026, 6, 5, 19, 0)
            slot(body, start, LocalDateTime(2026, 12, 5, 19, 0), LocalDate(2026, 12, 22)) shouldBe LocalDateTime(2027, 1, 5, 19, 0)
        }

        test("leap day: yearly on 29 February goes from 2028 to 2032") {
            val body = "FREQ=YEARLY;INTERVAL=1"
            val start = LocalDateTime(2028, 2, 29, 19, 0)
            slot(body, start, start, LocalDate(2028, 3, 1), horizon = 1700) shouldBe LocalDateTime(2032, 2, 29, 19, 0)
        }

        test("standstill: a series idle for six months yields only the next future slot") {
            val body = "FREQ=WEEKLY;INTERVAL=1;BYDAY=TU"
            val start = LocalDateTime(2027, 1, 5, 19, 0)
            val lastPlanned = LocalDateTime(2027, 1, 5, 19, 0)
            val next = slot(body, start, lastPlanned, LocalDate(2027, 7, 6))!!
            next shouldBe LocalDateTime(2027, 7, 6, 19, 0)
        }

        test("a start ten years back still works (EXPAND_FROM_LIMIT is not reached)") {
            val body = "FREQ=WEEKLY;INTERVAL=1;BYDAY=TU"
            val start = LocalDateTime(2016, 1, 5, 19, 0)
            val next = slot(body, start, start.minusMinute(), LocalDate(2026, 1, 6))!!
            next shouldBe LocalDateTime(2026, 1, 6, 19, 0)
        }

        test("the n-th weekday rule works and a rule whose slot is before today is skipped") {
            val body = "FREQ=MONTHLY;INTERVAL=1;BYDAY=1MO"
            val rule =
                RecurrenceRuleInput(
                    frequency = RecurrenceFrequency.MONTHLY,
                    byMonthlyWeekday = MonthlyWeekdayRule(ordinal = 1, weekday = RecurrenceWeekday.MO),
                )
            MeetingSeriesRule.validate(rule = rule, dtstart = LocalDateTime(2027, 1, 4, 19, 0), zone = berlin) shouldBe body
            slot(body, LocalDateTime(2027, 1, 4, 19, 0), LocalDateTime(2027, 1, 4, 19, 0), LocalDate(2027, 2, 5)) shouldBe
                LocalDateTime(2027, 3, 1, 19, 0)
        }

        test("the zone is not the process zone: the same wall clock is produced for another instance zone") {
            val body = "FREQ=WEEKLY;INTERVAL=1;BYDAY=TU"
            val start = LocalDateTime(2027, 1, 5, 19, 0)
            MeetingSeriesRule.nextSlot(
                body = body,
                dtstart = start,
                zone = ZoneId.of("America/New_York"),
                after = start,
                today = LocalDate(2027, 1, 6),
                horizonDays = 100,
            ) shouldBe
                LocalDateTime(2027, 1, 12, 19, 0)
            TimeZone.currentSystemDefault() // the helper must not read it
        }
    })

private fun LocalDateTime.minusMinute(): LocalDateTime =
    kotlinx.datetime.LocalDateTime
        .parse(
            java.time.LocalDateTime
                .of(year, month.ordinal + 1, day, hour, minute)
                .minusMinutes(1)
                .toString(),
        )
