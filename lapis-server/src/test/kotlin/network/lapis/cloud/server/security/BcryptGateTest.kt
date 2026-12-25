package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class BcryptGateTest :
    FunSpec({
        test("never more than the permitted number run at once") {
            val gate = BcryptGate(permits = 3, acquireTimeout = 30.seconds)
            val running = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val results =
                coroutineScope {
                    (1..20)
                        .map {
                            async(Dispatchers.Default) {
                                gate.withPermitOrNull {
                                    val now = running.incrementAndGet()
                                    peak.updateAndGet { maxOf(it, now) }
                                    Thread.sleep(20)
                                    running.decrementAndGet()
                                    "done"
                                }
                            }
                        }.awaitAll()
                }
            results.all { it == "done" } shouldBe true
            (peak.get() <= 3) shouldBe true
        }

        test("a caller that cannot get a permit in time gets null, and the permit is not lost afterwards") {
            val gate = BcryptGate(permits = 1, acquireTimeout = 100.milliseconds)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            coroutineScope {
                val holder =
                    launch(Dispatchers.Default) {
                        gate.withPermitOrNull {
                            started.countDown()
                            release.await()
                        }
                    }
                started.await()
                gate.withPermitOrNull { "x" } shouldBe null
                release.countDown()
                holder.join()
            }
            gate.withPermitOrNull { "again" } shouldBe "again"
        }

        test("cancelling a running verification returns the permit") {
            val gate = BcryptGate(permits = 1, acquireTimeout = 200.milliseconds)
            val started = CountDownLatch(1)
            coroutineScope {
                val job =
                    launch(Dispatchers.Default) {
                        gate.withPermitOrNull {
                            started.countDown()
                            Thread.sleep(300)
                        }
                    }
                started.await()
                delay(10)
                job.cancel()
                job.join()
            }
            withTimeoutOrNull(2.seconds) { gate.withPermitOrNull { "ok" } } shouldBe "ok"
        }

        test("no permit leaks when many waiters race a very short timeout") {
            val permits = 3
            val gate = BcryptGate(permits = permits, acquireTimeout = 1.milliseconds)
            coroutineScope {
                (1..500)
                    .map {
                        async(Dispatchers.Default) { gate.withPermitOrNull { Thread.sleep(1) } }
                    }.awaitAll()
            }
            val gateAgain = BcryptGate(permits = permits, acquireTimeout = 2.seconds)
            // All permits of the stressed gate must still be available at the same time.
            val inside = CountDownLatch(permits)
            val proceed = CountDownLatch(1)
            coroutineScope {
                val holders =
                    (1..permits).map {
                        launch(Dispatchers.Default) {
                            gate.withPermitOrNull {
                                inside.countDown()
                                proceed.await()
                            }
                        }
                    }
                // Poll so a leaked permit fails the test instead of hanging.
                val all = withContext(Dispatchers.IO) { inside.await(5, java.util.concurrent.TimeUnit.SECONDS) }
                proceed.countDown()
                holders.forEach { it.join() }
                all shouldBe true
            }
            gateAgain.withPermitOrNull { 1 } shouldBe 1
        }
    })
