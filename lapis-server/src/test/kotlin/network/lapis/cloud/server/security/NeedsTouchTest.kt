package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.security.OnlineSessionCountsSupport.minus
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

/** V1.9.392 (PERF-05) -- the boundary of the `last_used_at` throttle. */
class NeedsTouchTest :
    FunSpec({
        val now = LocalDateTime.parse("2200-01-01T12:00:00")

        test("never used is stale") {
            needsTouch(lastUsedAt = null, now = now) shouldBe true
        }

        test("up to exactly 60 s old is not stale, one microsecond more is") {
            needsTouch(lastUsedAt = now, now = now) shouldBe false
            needsTouch(lastUsedAt = now.minus(59.seconds + 999_999.microseconds), now = now) shouldBe false
            needsTouch(lastUsedAt = now.minus(60.seconds), now = now) shouldBe false
            needsTouch(lastUsedAt = now.minus(60.seconds + 1.microseconds), now = now) shouldBe true
        }
    })
