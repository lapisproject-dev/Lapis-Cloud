package network.lapis.cloud.server.ops

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

class PollerLoopGateTest :
    FunSpec({
        test("ticks are skipped while the gate is closed, the heartbeat stays healthy, ticks resume afterwards") {
            val gate = MaintenanceGate()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ticks = AtomicInteger()
            val liveness = PollerLiveness(name = "gated", expectedInterval = { 1.milliseconds })
            try {
                scope.launchPollerLoop(liveness = liveness, interval = { 1.milliseconds }, gate = gate) { ticks.incrementAndGet() }
                while (ticks.get() == 0) Thread.sleep(2)
                gate.runExclusive(name = "t") {
                    val before = ticks.get()
                    Thread.sleep(200)
                    ticks.get() shouldBe before
                    liveness.status() shouldBe LivenessStatus.OK
                }
                val after = ticks.get()
                Thread.sleep(100)
                (ticks.get() > after) shouldBe true
            } finally {
                scope.cancel()
            }
        }
    })
