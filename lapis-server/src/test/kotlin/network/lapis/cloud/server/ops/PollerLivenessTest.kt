package network.lapis.cloud.server.ops

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class PollerLivenessTest :
    FunSpec({
        test("a loop that was never started is OK however much time passes") {
            val time = TestTimeSource()
            val l = PollerLiveness(name = "p", expectedInterval = { 10.seconds }, timeSource = time)
            time += 10.minutes
            l.status() shouldBe LivenessStatus.OK
        }

        test("OK while ticks keep finishing within 3 x interval + 1 minute") {
            val time = TestTimeSource()
            val l = PollerLiveness(name = "p", expectedInterval = { 60.seconds }, timeSource = time)
            l.markStarted()
            time += 4.minutes
            l.status() shouldBe LivenessStatus.OK
            l.tickStarted()
            time += 1.seconds
            l.tickFinished()
            time += 4.minutes
            l.status() shouldBe LivenessStatus.OK
        }

        test("STALLED when idle for longer than 3 x interval + 1 minute") {
            val time = TestTimeSource()
            val l = PollerLiveness(name = "p", expectedInterval = { 60.seconds }, timeSource = time)
            l.markStarted()
            time += 4.minutes + 1.seconds
            l.status() shouldBe LivenessStatus.STALLED
        }

        test("STALLED when one tick runs longer than maxTickDuration, OK before") {
            val time = TestTimeSource()
            val l = PollerLiveness(name = "p", expectedInterval = { 60.seconds }, maxTickDuration = 15.minutes, timeSource = time)
            l.markStarted()
            l.tickStarted()
            time += 14.minutes
            l.status() shouldBe LivenessStatus.OK
            time += 2.minutes
            l.status() shouldBe LivenessStatus.STALLED
            l.tickFinished()
            l.status() shouldBe LivenessStatus.OK
        }

        test("DEAD after markDead, and it wins over everything else") {
            val l = PollerLiveness(name = "p", expectedInterval = { 60.seconds })
            l.markStarted()
            l.markDead()
            l.status() shouldBe LivenessStatus.DEAD
            l.markStarted()
            l.status() shouldBe LivenessStatus.OK
        }

        test("the interval is read dynamically") {
            val time = TestTimeSource()
            var interval = 10.seconds
            val l = PollerLiveness(name = "p", expectedInterval = { interval }, timeSource = time)
            l.markStarted()
            time += 3.minutes
            l.status() shouldBe LivenessStatus.STALLED
            interval = 2.minutes
            l.status() shouldBe LivenessStatus.OK
        }

        test("stopped is OK again") {
            val time = TestTimeSource()
            val l = PollerLiveness(name = "p", expectedInterval = { 10.seconds }, timeSource = time)
            l.markStarted()
            l.markStopped()
            time += 1.minutes * 60
            l.status() shouldBe LivenessStatus.OK
        }
    })
