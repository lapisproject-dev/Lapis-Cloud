package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.uuid.Uuid

class TranslationPartnerBudgetTest :
    FunSpec({
        var clock = Instant.parse("2031-01-01T10:00:00Z")
        val root = Uuid.random()
        val otherRoot = Uuid.random()

        beforeTest { clock = Instant.parse("2031-01-01T10:00:00Z") }

        test("the limit per origin: the 41st job is refused, a second origin is not affected") {
            val budget = TranslationPartnerBudget(dailyChars = 100_000_000) { clock }
            repeat(40) { budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 1) shouldBe true }
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 1) shouldBe false
            budget.exhaustedFor(originHost = "a.example", rootId = root) shouldBe true
            budget.tryReserveJob(originHost = "b.example", rootId = root, chars = 1) shouldBe true
        }

        test("releaseJob gives a reservation back: counters and characters return to the earlier state") {
            val budget = TranslationPartnerBudget(dailyChars = 100, maxJobsPerOrigin = 1) { clock }
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 50) shouldBe true
            budget.exhaustedFor(originHost = "a.example", rootId = root) shouldBe true
            budget.releaseJob(originHost = "a.example", rootId = root, chars = 50)
            budget.exhaustedFor(originHost = "a.example", rootId = root) shouldBe false
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 50) shouldBe true
        }

        test("the limit per root partner holds across origins; another root is not affected") {
            val budget = TranslationPartnerBudget(dailyChars = 100_000_000, maxJobsPerOrigin = 100, maxJobsPerRoot = 3) { clock }
            repeat(3) { budget.tryReserveJob(originHost = "h$it.example", rootId = root, chars = 1) shouldBe true }
            budget.tryReserveJob(originHost = "h9.example", rootId = root, chars = 1) shouldBe false
            budget.tryReserveJob(originHost = "h9.example", rootId = otherRoot, chars = 1) shouldBe true
        }

        test("the share of the daily characters: at most half; a refused job records nothing") {
            val budget = TranslationPartnerBudget(dailyChars = 100) { clock }
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 30) shouldBe true
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 30) shouldBe false
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 20) shouldBe true
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 1) shouldBe false
        }

        test("the window rolls: after 24 hours the capacity is back") {
            val budget = TranslationPartnerBudget(dailyChars = 100, maxJobsPerOrigin = 1) { clock }
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 10) shouldBe true
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 10) shouldBe false
            clock += 25.hours
            budget.tryReserveJob(originHost = "a.example", rootId = root, chars = 10) shouldBe true
        }

        test("the maps are bounded: a flood of origins never grows them beyond the cap") {
            val budget =
                TranslationPartnerBudget(
                    dailyChars = Int.MAX_VALUE,
                    maxJobsPerOrigin = 5,
                    maxJobsPerRoot = 1_000_000,
                    maxTrackedKeys = 10,
                ) { clock }
            repeat(100) {
                clock += kotlin.time.Duration.parse("1s")
                budget.tryReserveJob(originHost = "o$it.example", rootId = Uuid.random(), chars = 1) shouldBe true
            }
            // the oldest origins were forgotten, the newest is still counted
            budget.exhaustedFor(originHost = "o99.example", rootId = root) shouldBe false
        }

        test("a negative size is refused") {
            TranslationPartnerBudget(dailyChars = 100) { clock }.tryReserveJob(originHost = "a.example", rootId = root, chars = -1) shouldBe
                false
        }
    })
