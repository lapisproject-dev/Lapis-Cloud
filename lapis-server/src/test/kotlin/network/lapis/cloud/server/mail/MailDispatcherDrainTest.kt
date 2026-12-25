package network.lapis.cloud.server.mail

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import network.lapis.cloud.server.ops.BackgroundTasks
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** V1.9.390 (REL-08) -- orderly mail drain on shutdown, and the OOM rule of the send workers (REL-05). */
class MailDispatcherDrainTest :
    FunSpec({
        fun transportOf(send: suspend (String) -> MailSendOutcome) =
            object : MailTransport {
                override suspend fun send(
                    to: String,
                    subject: String,
                    plainTextBody: String,
                    htmlBody: String,
                ): MailSendOutcome = send(to)
            }

        fun MailDispatcher.offer(to: String) =
            enqueue(to = to, subject = "subject-secret", plainTextBody = "p", htmlBody = "h", purpose = "test")

        test("drain delivers queued mail with a slow transport within the limit") {
            val sent = CopyOnWriteArrayList<String>()
            val dispatcher =
                MailDispatcher(
                    transport =
                        transportOf {
                            delay(100)
                            sent += it
                            MailSendOutcome.Sent
                        },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                    maxConcurrentSends = 1,
                    queueCapacity = 8,
                )
            repeat(3) { dispatcher.offer("a$it@example.org") }
            runBlocking { dispatcher.drain(10.seconds) }
            sent.size shouldBe 3
        }

        test("when the limit is exceeded the rest is discarded and the log names only the number") {
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            root.addAppender(appender)
            try {
                val release = CompletableDeferred<Unit>()
                val dispatcher =
                    MailDispatcher(
                        transport =
                            transportOf {
                                release.await()
                                MailSendOutcome.Sent
                            },
                        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                        maxConcurrentSends = 1,
                        queueCapacity = 8,
                    )
                repeat(4) { dispatcher.offer("recipient$it@example.org") }
                runBlocking { delay(200) }
                runBlocking { dispatcher.drain(300.milliseconds) }
                val texts = synchronized(appender) { appender.list.toList() }.map { it.formattedMessage }
                texts.any { it.contains("limit reached") && it.contains("3 queued mail") } shouldBe true
                texts.forEach {
                    it.shouldNotContain("recipient")
                    it.shouldNotContain("subject-secret")
                }
            } finally {
                root.detachAppender(appender)
            }
        }

        test("BackgroundTasks with a drain limit equal to the mail limit still logs the discard and cancels the worker scope") {
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            root.addAppender(appender)
            val release = CompletableDeferred<Unit>()
            try {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val dispatcher =
                    MailDispatcher(
                        transport =
                            transportOf {
                                release.await()
                                MailSendOutcome.Sent
                            },
                        scope = scope,
                        maxConcurrentSends = 1,
                        queueCapacity = 8,
                    )
                repeat(4) { dispatcher.offer("recipient$it@example.org") }
                runBlocking { delay(200) }
                val limit = 300.milliseconds
                val tasks = BackgroundTasks(pollerJoinLimit = 1.seconds, drainLimit = limit)
                tasks.registerDrain(name = "MailDispatcher") { dispatcher.drain(limit) }
                tasks.stopAll()
                val texts = synchronized(appender) { appender.list.toList() }.map { it.formattedMessage }
                texts.any { it.contains("limit reached") && it.contains("3 queued mail") } shouldBe true
                scope.coroutineContext[Job]!!.isCancelled shouldBe true
            } finally {
                release.complete(Unit)
                root.detachAppender(appender)
            }
        }

        test("shutdown() stays immediate") {
            val dispatcher =
                MailDispatcher(
                    transport = transportOf { MailSendOutcome.Sent },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                )
            dispatcher.shutdown()
            dispatcher.offer("x@example.org") shouldBe false
        }

        test("an OutOfMemoryError from the transport ends the worker (it is not swallowed)") {
            val calls = AtomicInteger()
            val handled = CopyOnWriteArrayList<Throwable>()
            val dispatcher =
                MailDispatcher(
                    transport =
                        transportOf {
                            if (calls.incrementAndGet() == 1) throw OutOfMemoryError("test")
                            MailSendOutcome.Sent
                        },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> handled += t }),
                    maxConcurrentSends = 1,
                    queueCapacity = 8,
                )
            dispatcher.offer("a@example.org")
            runBlocking { withTimeout(10.seconds) { while (handled.isEmpty()) delay(10) } }
            dispatcher.offer("b@example.org")
            runBlocking { delay(300) }
            calls.get() shouldBe 1
            dispatcher.shutdown()
        }
    })
