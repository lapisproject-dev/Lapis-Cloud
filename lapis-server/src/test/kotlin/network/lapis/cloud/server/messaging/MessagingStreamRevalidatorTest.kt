package network.lapis.cloud.server.messaging

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestScope
import io.kotest.engine.coroutines.testScheduler
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private fun MessagingEventHub.open(hash: String): MessagingEventHub.Stream =
    (tryOpen(memberId = Uuid.random(), sessionTokenHash = hash) as MessagingEventHub.OpenResult.Opened).stream

/** V1.9.392 (PERF-13) -- the sweep in isolation: a fake verdict, a real hub. */
class MessagingStreamRevalidatorTest :
    FunSpec({
        fun revalidator(
            hub: MessagingEventHub,
            clock: () -> Long = System::nanoTime,
            verdict: (Set<String>) -> MessagingStreamRevalidator.Verdict,
        ) = MessagingStreamRevalidator(hub = hub, interval = 25.seconds, verdict = verdict, nanoTime = clock)

        test("three streams on two sessions cost exactly one check per sweep") {
            val hub = MessagingEventHub()
            val calls = mutableListOf<Set<String>>()
            val sweeper =
                revalidator(hub) {
                    calls += it
                    MessagingStreamRevalidator.Verdict(switchOn = true, allowed = it)
                }
            val streams = listOf(hub.open("h1"), hub.open("h1"), hub.open("h2"))
            sweeper.sweepOnce()
            calls shouldBe listOf(setOf("h1", "h2"))
            streams.map { it.closed.isCompleted } shouldBe listOf(false, false, false)
        }

        test("a disallowed session closes only its own streams; a switched-off feature closes all") {
            val hub = MessagingEventHub()
            var switchOn = true
            val sweeper = revalidator(hub) { MessagingStreamRevalidator.Verdict(switchOn = switchOn, allowed = it - "h1") }
            val a = hub.open("h1")
            val b = hub.open("h1")
            val c = hub.open("h2")
            sweeper.sweepOnce()
            listOf(a, b, c).map { it.closed.isCompleted } shouldBe listOf(true, true, false)
            switchOn = false
            sweeper.sweepOnce()
            c.closed.isCompleted shouldBe true
        }

        test("a failing check closes every stream and is rethrown") {
            val hub = MessagingEventHub()
            val sweeper = revalidator(hub) { throw IllegalStateException("database down") }
            val a = hub.open("h1")
            val b = hub.open("h2")
            shouldThrow<IllegalStateException> { sweeper.sweepOnce() }
            listOf(a, b).map { it.closed.isCompleted } shouldBe listOf(true, true)
            sweeper.isFresh() shouldBe false
        }

        test("without an open stream no check runs, and the sweep still counts as successful") {
            var calls = 0
            val sweeper =
                revalidator(MessagingEventHub()) {
                    calls++
                    MessagingStreamRevalidator.Verdict(switchOn = true, allowed = it)
                }
            sweeper.isFresh() shouldBe false
            sweeper.sweepOnce()
            calls shouldBe 0
            sweeper.isFresh() shouldBe true
        }

        test("fresh up to exactly one interval plus 5 s, stale one nanosecond later") {
            val time = AtomicLong(1_000)
            val sweeper =
                revalidator(MessagingEventHub(), clock = time::get) { MessagingStreamRevalidator.Verdict(switchOn = true, allowed = it) }
            sweeper.sweepOnce()
            time.set(1_000 + 30.seconds.inWholeNanoseconds)
            sweeper.isFresh() shouldBe true
            time.incrementAndGet()
            sweeper.isFresh() shouldBe false
        }

        test("a change at any point of the cycle closes the stream within one interval (virtual time)").config(coroutineTestScope = true) {
            val interval = 25.seconds
            for (offset in listOf(0.milliseconds, 1.milliseconds, interval / 2, interval - 1.milliseconds)) {
                boundFor(intervalMs = interval.inWholeMilliseconds, offsetMs = offset.inWholeMilliseconds)
            }
        }
    })

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.boundFor(
    intervalMs: Long,
    offsetMs: Long,
) {
    val hub = MessagingEventHub()
    var sweeps = 0
    var revoked = false
    val scope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
    val sweeper =
        MessagingStreamRevalidator(
            hub = hub,
            interval = intervalMs.milliseconds,
            verdict = {
                sweeps++
                MessagingStreamRevalidator.Verdict(switchOn = true, allowed = if (revoked) emptySet() else it)
            },
            nanoTime = { testScheduler.currentTime * 1_000_000 },
            scope = scope,
            ioDispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher,
        )
    val stream = hub.open("h1")
    sweeper.start()
    try {
        while (sweeps < 1) delay(1)
        delay(offsetMs)
        revoked = true
        val changedAt = testScheduler.currentTime
        while (!stream.closed.isCompleted) delay(1)
        (testScheduler.currentTime - changedAt) shouldBeLessThanOrEqual intervalMs
    } finally {
        sweeper.stop()
        scope.cancel()
    }
}
