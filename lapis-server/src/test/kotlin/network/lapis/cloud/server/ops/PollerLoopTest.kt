package network.lapis.cloud.server.ops

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PollerLoopTest :
    FunSpec({
        suspend fun awaitUntil(condition: () -> Boolean) {
            withTimeout(10.seconds) { while (!condition()) delay(10) }
        }

        fun <T> capturingLogs(block: (ListAppender<ILoggingEvent>) -> T): T {
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            root.addAppender(appender)
            try {
                return block(appender)
            } finally {
                root.detachAppender(appender)
            }
        }

        test("classifier: VM errors except StackOverflowError are fatal, everything else is survivable") {
            OutOfMemoryError().isFatalForBackgroundWork() shouldBe true
            InternalError().isFatalForBackgroundWork() shouldBe true
            StackOverflowError().isFatalForBackgroundWork() shouldBe false
            ExceptionInInitializerError().isFatalForBackgroundWork() shouldBe false
            NoClassDefFoundError().isFatalForBackgroundWork() shouldBe false
            IllegalStateException().isFatalForBackgroundWork() shouldBe false
            CancellationException().isFatalForBackgroundWork() shouldBe false
        }

        test("the loop survives runtime exceptions and non-fatal errors and keeps ticking") {
            val scope = pollerScope("PollerLoopTest")
            val liveness = PollerLiveness(name = "PollerLoopTest", expectedInterval = { 20.milliseconds })
            val ticks = AtomicInteger()
            val failures =
                listOf<() -> Throwable>(
                    { IllegalStateException("x") },
                    { ExceptionInInitializerError() },
                    { NoClassDefFoundError() },
                    { StackOverflowError() },
                )
            try {
                scope.launchPollerLoop(liveness = liveness, interval = { 20.milliseconds }) {
                    val n = ticks.incrementAndGet()
                    if (n <= failures.size) throw failures[n - 1]()
                }
                runBlocking { awaitUntil { ticks.get() >= failures.size + 3 } }
                liveness.status() shouldBe LivenessStatus.OK
            } finally {
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }

        test("cancellation ends the loop without an ERROR log") {
            capturingLogs { appender ->
                val scope = pollerScope("PollerLoopTest")
                val liveness = PollerLiveness(name = "PollerLoopTest", expectedInterval = { 20.milliseconds })
                val ticks = AtomicInteger()
                val job = scope.launchPollerLoop(liveness = liveness, interval = { 20.milliseconds }) { ticks.incrementAndGet() }
                runBlocking {
                    awaitUntil { ticks.get() >= 2 }
                    job.cancel()
                    job.join()
                }
                job.isCancelled shouldBe true
                appender.list.none { it.level == Level.ERROR } shouldBe true
            }
        }

        test("an OutOfMemoryError ends the loop, marks it DEAD, reaches the handler, and sibling coroutines live on") {
            val handled = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val scope =
                CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> handled += t })
            val liveness = PollerLiveness(name = "PollerLoopTest", expectedInterval = { 20.milliseconds })
            val sibling = AtomicInteger()
            try {
                scope.launch {
                    while (true) {
                        sibling.incrementAndGet()
                        delay(10)
                    }
                }
                val job = scope.launchPollerLoop(liveness = liveness, interval = { 20.milliseconds }) { throw OutOfMemoryError("test") }
                runBlocking { withTimeout(10.seconds) { job.join() } }
                liveness.status() shouldBe LivenessStatus.DEAD
                handled.map { it::class } shouldContain OutOfMemoryError::class
                val seen = sibling.get()
                runBlocking { awaitUntil { sibling.get() > seen } }
            } finally {
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }

        test("the log carries only the class name, never the message") {
            capturingLogs { appender ->
                val scope = pollerScope("PollerLoopTest")
                val liveness = PollerLiveness(name = "PollerLoopTest", expectedInterval = { 20.milliseconds })
                val ticks = AtomicInteger()
                try {
                    scope.launchPollerLoop(liveness = liveness, interval = { 20.milliseconds }) {
                        ticks.incrementAndGet()
                        error("secret@example.org")
                    }
                    runBlocking { awaitUntil { ticks.get() >= 2 } }
                } finally {
                    scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                }
                val texts = appender.list.map { it.formattedMessage + (it.throwableProxy?.message ?: "") }
                texts.any { it.contains("PollerLoopTest: tick failed (IllegalStateException)") } shouldBe true
                texts.forEach { it shouldNotContain "secret@example.org" }
            }
        }

        test("the exception handler logs only name and class") {
            capturingLogs { appender ->
                val scope = pollerScope("HandlerTest")
                runBlocking {
                    scope.launch { throw IllegalArgumentException("secret@example.org") }.join()
                }
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                val texts = appender.list.map { it.formattedMessage + (it.throwableProxy?.message ?: "") }
                texts.any { it.contains("HandlerTest: background coroutine ended (IllegalArgumentException)") } shouldBe true
                texts.forEach { it shouldNotContain "secret@example.org" }
            }
        }
    })
