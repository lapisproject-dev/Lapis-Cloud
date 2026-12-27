package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

private class SlidingClock : Clock {
    var now: Instant = Instant.fromEpochSeconds(1_000_000)

    override fun now(): Instant = now
}

class AdminActionRateLimiterTest :
    FunSpec({
        test("a sliding window per action and member") {
            val clock = SlidingClock()
            val limiter = AdminActionRateLimiter(limit = 2, window = 1.minutes, clock = clock)
            val member = Uuid.random()
            limiter.tryAcquire(action = "a", memberId = member) shouldBe true
            clock.now += 30.seconds
            limiter.tryAcquire(action = "a", memberId = member) shouldBe true
            limiter.tryAcquire(action = "a", memberId = member) shouldBe false
            limiter.tryAcquire(action = "b", memberId = member) shouldBe true
            limiter.tryAcquire(action = "a", memberId = Uuid.random()) shouldBe true
            clock.now += 31.seconds
            limiter.tryAcquire(action = "a", memberId = member) shouldBe true
        }

        test("the number of tracked windows is capped") {
            val limiter = AdminActionRateLimiter(limit = 1, window = 1.minutes, maxEntries = 2)
            limiter.tryAcquire(action = "a", memberId = Uuid.random()) shouldBe true
            limiter.tryAcquire(action = "a", memberId = Uuid.random()) shouldBe true
            limiter.tryAcquire(action = "a", memberId = Uuid.random()) shouldBe false
        }
    })
