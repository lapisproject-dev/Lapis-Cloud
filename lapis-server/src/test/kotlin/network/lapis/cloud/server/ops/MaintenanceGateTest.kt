package network.lapis.cloud.server.ops

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.shared.rpc.ServiceBusyException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class MaintenanceGateTest :
    FunSpec({
        test("background work enters while open and is refused while closed") {
            val gate = MaintenanceGate()
            gate.tryEnterBackground() shouldBe true
            gate.exitBackground()
            gate.runExclusive(name = "t") {
                gate.isClosed shouldBe true
                gate.tryEnterBackground() shouldBe false
            }
            gate.isClosed shouldBe false
            gate.tryEnterBackground() shouldBe true
            gate.exitBackground()
        }

        test("closing waits for work in flight, which may still write during the drain") {
            val gate = MaintenanceGate(drainTimeout = 10.seconds)
            gate.tryEnterBackground() shouldBe true
            val ended = AtomicBoolean(false)
            val worker =
                thread {
                    while (!gate.isClosed) Thread.sleep(2)
                    gate.requireWritesAllowed()
                    ended.set(true)
                    gate.exitBackground()
                }
            gate.runExclusive(name = "t") { ended.get() shouldBe true }
            worker.join()
        }

        test("a drain timeout reopens and throws before the block") {
            val gate = MaintenanceGate(drainTimeout = 50.milliseconds)
            gate.tryEnterBackground() shouldBe true
            var ran = false
            (runCatching { gate.runExclusive(name = "t") { ran = true } }.exceptionOrNull() is RestoreBusyException) shouldBe true
            ran shouldBe false
            gate.isClosed shouldBe false
        }

        test("a second close is refused, only the owner thread may write, and an exception reopens the gate") {
            val gate = MaintenanceGate()
            val inside = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder =
                thread {
                    gate.runExclusive(name = "first") {
                        gate.requireWritesAllowed()
                        gate.isOwnerThread() shouldBe true
                        inside.countDown()
                        release.await()
                    }
                }
            inside.await()
            (runCatching { gate.runExclusive(name = "second") {} }.exceptionOrNull() is RestoreBusyException) shouldBe true
            gate.isOwnerThread() shouldBe false
            (runCatching { gate.requireWritesAllowed() }.exceptionOrNull() is ServiceBusyException) shouldBe true
            release.countDown()
            holder.join()
            gate.requireWritesAllowed()
            runCatching { gate.runExclusive(name = "boom") { error("boom") } }
            gate.isClosed shouldBe false
        }

        test("under load no background unit ever runs while the block runs") {
            val gate = MaintenanceGate(drainTimeout = 10.seconds)
            val running = AtomicInteger()
            val violations = AtomicInteger()
            val stop = AtomicBoolean(false)
            val workers =
                (1..8).map {
                    thread {
                        while (!stop.get()) {
                            if (gate.tryEnterBackground()) {
                                running.incrementAndGet()
                                running.decrementAndGet()
                                gate.exitBackground()
                            }
                        }
                    }
                }
            repeat(50) {
                gate.runExclusive(name = "t") {
                    if (running.get() != 0) violations.incrementAndGet()
                    Thread.sleep(1)
                    if (running.get() != 0) violations.incrementAndGet()
                }
            }
            stop.set(true)
            workers.forEach { it.join() }
            violations.get() shouldBe 0
        }
    })
