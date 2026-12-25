package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

private class TestClock(
    var instant: Instant = Instant.fromEpochSeconds(1_700_000_000),
) : Clock {
    override fun now(): Instant = instant

    fun advance(by: Duration) {
        instant += by
    }
}

class LoginEmailThrottleTest :
    FunSpec({
        test("five attempts pass, the sixth waits at most one refill interval") {
            val clock = TestClock()
            val throttle = LoginEmailThrottle(clock = clock)
            repeat(5) { throttle.tryTake("a") shouldBe LoginEmailThrottle.Take.Allowed }
            val wait = throttle.tryTake("a").shouldBeInstanceOf<LoginEmailThrottle.Take.Wait>()
            (wait.retryAfter <= 3.minutes) shouldBe true
            (wait.retryAfter > Duration.ZERO) shouldBe true
        }

        test("after one refill interval one more attempt is allowed -- not a 15 minute lock") {
            val clock = TestClock()
            val throttle = LoginEmailThrottle(clock = clock)
            repeat(5) { throttle.tryTake("a") }
            clock.advance(2.minutes)
            throttle.tryTake("a").shouldBeInstanceOf<LoginEmailThrottle.Take.Wait>()
            clock.advance(1.minutes)
            throttle.tryTake("a") shouldBe LoginEmailThrottle.Take.Allowed
            throttle.tryTake("a").shouldBeInstanceOf<LoginEmailThrottle.Take.Wait>()
        }

        test("long-run ceiling is five attempts per fifteen minutes") {
            val clock = TestClock()
            val throttle = LoginEmailThrottle(clock = clock)
            var allowed = 0
            repeat(15 * 60) {
                if (throttle.tryTake("a") == LoginEmailThrottle.Take.Allowed) allowed++
                clock.advance(1.minutes / 60)
            }
            // 5 initial + one per 3 minutes over 15 minutes (5 more) -- the sustained rate is 5 per 15 minutes.
            (allowed in 9..11) shouldBe true
        }

        test("refund gives a token back, reset refills the bucket, keys are independent") {
            val clock = TestClock()
            val throttle = LoginEmailThrottle(clock = clock)
            repeat(5) { throttle.tryTake("a") }
            throttle.refund("a")
            throttle.tryTake("a") shouldBe LoginEmailThrottle.Take.Allowed
            throttle.tryTake("a").shouldBeInstanceOf<LoginEmailThrottle.Take.Wait>()
            throttle.tryTake("b") shouldBe LoginEmailThrottle.Take.Allowed
            throttle.reset("a")
            repeat(5) { throttle.tryTake("a") shouldBe LoginEmailThrottle.Take.Allowed }
        }

        test("refund never pushes the bucket above capacity") {
            val throttle = LoginEmailThrottle(clock = TestClock())
            repeat(10) { throttle.refund("a") }
            repeat(5) { throttle.tryTake("a") shouldBe LoginEmailThrottle.Take.Allowed }
            throttle.tryTake("a").shouldBeInstanceOf<LoginEmailThrottle.Take.Wait>()
        }

        test("the map is bounded: full buckets are swept when the tracked-key cap is exceeded") {
            val clock = TestClock()
            val throttle = LoginEmailThrottle(maxTrackedKeys = 10, clock = clock)
            repeat(50) { throttle.tryTake("k$it") }
            clock.advance(60.minutes)
            repeat(50) { throttle.tryTake("n$it") shouldBe LoginEmailThrottle.Take.Allowed }
        }

        test("the sweep runs at most once per refill interval") {
            val clock = TestClock()
            val throttle = LoginEmailThrottle(maxTrackedKeys = 10, clock = clock)
            repeat(50) { throttle.tryTake("k$it") } // first over-capacity call sweeps (nothing full yet)
            clock.advance(60.minutes) // all buckets are full again, but no sweep has run for them
            throttle.tryTake("trigger") shouldBe LoginEmailThrottle.Take.Allowed
            repeat(50) { throttle.tryTake("n$it") shouldBe LoginEmailThrottle.Take.Allowed }
        }
    })
