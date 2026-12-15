package network.lapis.cloud.server.governance.series

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** V1.9.376 -- the motion deadline arithmetic: the deadline day still counts, month ends, year change, daylight saving time. */
class MotionDeadlineTest :
    FunSpec({
        test("no deadline never counts as passed") {
            MotionDeadline.isPassed(deadline = null, today = LocalDate(2030, 1, 1)) shouldBe false
            MotionDeadline.forSlot(series = null, at = LocalDateTime(2030, 1, 10, 19, 0)) shouldBe null
        }

        test("the deadline day itself still counts, it is passed from the next day") {
            val deadline = LocalDate(2026, 12, 20)
            MotionDeadline.isPassed(deadline = deadline, today = LocalDate(2026, 12, 19)) shouldBe false
            MotionDeadline.isPassed(deadline = deadline, today = LocalDate(2026, 12, 20)) shouldBe false
            MotionDeadline.isPassed(deadline = deadline, today = LocalDate(2026, 12, 21)) shouldBe true
        }

        test("month end and year change are plain calendar days") {
            val march = LocalDate(2027, 3, 1)
            LocalDate(2027, 3, 1).let { MotionDeadline.isPassed(deadline = LocalDate(2027, 2, 28), today = it) } shouldBe true
            MotionDeadline.isPassed(deadline = LocalDate(2027, 2, 28), today = LocalDate(2027, 2, 28)) shouldBe false
            MotionDeadline.isPassed(deadline = LocalDate(2026, 12, 31), today = LocalDate(2027, 1, 1)) shouldBe true
            MotionDeadline.isPassed(deadline = LocalDate(2026, 12, 31), today = LocalDate(2026, 12, 31)) shouldBe false
        }

        test("the day of the system clock in Europe/Berlin decides, also around the daylight saving switch and at 22:30 / 23:30 UTC") {
            val berlin = TimeZone.of("Europe/Berlin")

            fun today(utc: String) = Instant.parse(utc).toLocalDateTime(berlin).date
            // winter time: 23:30 UTC is already the next Berlin day
            today("2026-12-20T22:30:00Z") shouldBe LocalDate(2026, 12, 20)
            today("2026-12-20T23:30:00Z") shouldBe LocalDate(2026, 12, 21)
            // summer time: 22:30 UTC is already the next Berlin day
            today("2027-07-20T21:30:00Z") shouldBe LocalDate(2027, 7, 20)
            today("2027-07-20T22:30:00Z") shouldBe LocalDate(2027, 7, 21)
            // last Sundays of March / October
            today("2027-03-27T23:30:00Z") shouldBe LocalDate(2027, 3, 28)
            today("2027-03-28T22:30:00Z") shouldBe LocalDate(2027, 3, 29)
            today("2027-10-30T22:30:00Z") shouldBe LocalDate(2027, 10, 31)
            today("2027-10-31T23:30:00Z") shouldBe LocalDate(2027, 11, 1)
            MotionDeadline.isPassed(deadline = LocalDate(2026, 12, 20), today = today("2026-12-20T23:30:00Z")) shouldBe true
            MotionDeadline.isPassed(deadline = LocalDate(2026, 12, 20), today = today("2026-12-20T22:30:00Z")) shouldBe false
        }
    })
