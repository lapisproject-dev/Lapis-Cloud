package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

class LoginRateLimiterConcurrencyTest :
    FunSpec({
        test("64 concurrent reservations on one key: exactly five win, every time") {
            repeat(50) { round ->
                val limiter = LoginRateLimiter()
                val results =
                    coroutineScope {
                        (1..64).map { async(Dispatchers.Default) { limiter.tryAcquire("login-ip:round$round") } }.awaitAll()
                    }
                results.count { it } shouldBe 5
            }
        }

        test("release gives exactly one slot back and never goes below zero") {
            val limiter = LoginRateLimiter()
            repeat(5) { limiter.tryAcquire("k") shouldBe true }
            limiter.tryAcquire("k") shouldBe false
            limiter.release("k")
            limiter.tryAcquire("k") shouldBe true
            limiter.tryAcquire("k") shouldBe false
            repeat(10) { limiter.release("fresh") }
            repeat(5) { limiter.tryAcquire("fresh") shouldBe true }
            limiter.tryAcquire("fresh") shouldBe false
        }
    })
