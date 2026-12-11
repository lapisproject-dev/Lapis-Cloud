package network.lapis.cloud.server.encounter

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeBetween
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.encounter.EncounterProximityBackoff.Key
import kotlin.uuid.Uuid

/** V1.9.363 -- the backoff on a controlled clock and a fixed jitter. */
class EncounterProximityBackoffTest :
    FunSpec({
        val session = Uuid.random()
        val key = Key(session = session, listener = "L")

        class Rig(
            var j: Double = 0.5,
        ) {
            var now = 0L
            val backoff = EncounterProximityBackoff(monoMs = { now }, jitter = { j })
        }

        test("normal failures wait 400, 800, 1600 ... capped at 10 s") {
            val r = Rig()
            val waits = (1..8).map { r.backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null) }
            waits shouldBe listOf(400L, 800L, 1600L, 3200L, 6400L, 10_000L, 10_000L, 10_000L)
        }

        test("rate-limited failures wait 1, 2, 4 ... capped at 30 s") {
            val r = Rig()
            val waits = (1..8).map { r.backoff.onFailure(key = key, rateLimited = true, retryAfterMs = null) }
            waits shouldBe listOf(1000L, 2000L, 4000L, 8000L, 16_000L, 30_000L, 30_000L, 30_000L)
        }

        test("Retry-After wins when longer, but stays capped at 30 s") {
            val r = Rig()
            r.backoff.onFailure(key = key, rateLimited = true, retryAfterMs = 5_000L) shouldBe 5_000L
            r.backoff.onFailure(key = Key(session = session, listener = "M"), rateLimited = true, retryAfterMs = 100L) shouldBe 1_000L
            r.backoff.onFailure(key = Key(session = session, listener = "N"), rateLimited = true, retryAfterMs = 30_000L) shouldBe 30_000L
        }

        test("jitter stays within plus or minus 20 percent") {
            val low = Rig(j = 0.0).backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null)
            val high = Rig(j = 1.0).backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null)
            low.shouldBeBetween(320L, 320L)
            high.shouldBeBetween(480L, 480L)
        }

        test("ready follows the clock, success resets, failing-since stays at the first failure of the streak") {
            val r = Rig()
            r.backoff.ready(key) shouldBe true
            r.now = 100
            r.backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null)
            r.backoff.ready(key) shouldBe false
            r.now = 499
            r.backoff.ready(key) shouldBe false
            r.now = 500
            r.backoff.ready(key) shouldBe true
            r.backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null)
            r.backoff.failingSinceMs(key) shouldBe 100L
            r.backoff.consecutiveFailures(key) shouldBe 2
            r.backoff.onSuccess(key)
            r.backoff.consecutiveFailures(key) shouldBe 0
            r.backoff.failingSinceMs(key) shouldBe null
        }

        test("forget and forgetListener clear only what they name") {
            val r = Rig()
            val other = Uuid.random()
            r.backoff.onFailure(key = key, rateLimited = false, retryAfterMs = null)
            r.backoff.onFailure(key = Key(session = session, listener = null), rateLimited = false, retryAfterMs = null)
            r.backoff.onFailure(key = Key(session = other, listener = "L"), rateLimited = false, retryAfterMs = null)
            r.backoff.forgetListener(session = session, listener = "L")
            r.backoff.consecutiveFailures(key) shouldBe 0
            r.backoff.consecutiveFailures(Key(session = session, listener = null)) shouldBe 1
            r.backoff.forget(session)
            r.backoff.consecutiveFailures(Key(session = session, listener = null)) shouldBe 0
            r.backoff.consecutiveFailures(Key(session = other, listener = "L")) shouldBe 1
        }

        test("no overflow after 10 000 failures") {
            val r = Rig()
            var last = 0L
            repeat(10_000) { last = r.backoff.onFailure(key = key, rateLimited = true, retryAfterMs = null) }
            last shouldBe 30_000L
        }
    })
