package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import network.lapis.cloud.server.ops.MaintenanceGate
import network.lapis.cloud.server.ops.PollerLiveness
import network.lapis.cloud.server.ops.RestoreBusyException
import network.lapis.cloud.server.ops.launchPollerLoop
import network.lapis.cloud.shared.rpc.ServiceBusyException
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** V1.9.395 (REL-03): no background writer runs while a restore writes. */
abstract class RestoreQuiescingScenarios(
    postgres: Boolean,
) : FunSpec({
        lateinit var source: WaveDatabase
        lateinit var admin: network.lapis.cloud.server.security.CurrentMember
        lateinit var bundle: java.io.File

        beforeSpec {
            source = newWaveDatabase(postgres)
            admin = seedWaveAdmin(source.database)
            recordAudit(database = source.database, actor = admin, note = "one")
            bundle = exportBundle(database = source.database, actor = admin)
        }
        afterSpec { source.close() }

        test("a polling writer gets no tick between the first table write and the reopening") {
            val target = newWaveDatabase(postgres)
            val gate = MaintenanceGate()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ticks = AtomicInteger()
            val ticksSeenInRestore = mutableSetOf<Int>()
            try {
                scope.launchPollerLoop(
                    liveness = PollerLiveness(name = "test", expectedInterval = { 1.milliseconds }),
                    interval = { 1.milliseconds },
                    gate = gate,
                ) {
                    ticks.incrementAndGet()
                    transaction(target.database) { exec("SELECT 1") }
                }
                while (ticks.get() == 0) Thread.sleep(5)
                restoreService(database = target.database, gate = gate, afterTableRestored = {
                    ticksSeenInRestore += ticks.get()
                    if (it == "member") Thread.sleep(50)
                }).restore(actor = admin, bundleFile = bundle)
                // the tick count never moved between the first and the last table
                ticksSeenInRestore.size shouldBe 1
                val before = ticks.get()
                Thread.sleep(100)
                (ticks.get() > before) shouldBe true
            } finally {
                scope.cancel()
                target.close()
            }
        }

        test("work in flight is waited for; if it does not end in time the restore is refused and the target stays empty") {
            val target = newWaveDatabase(postgres)
            try {
                val gate = MaintenanceGate(drainTimeout = 200.milliseconds)
                gate.tryEnterBackground() shouldBe true
                val failure =
                    runCatching {
                        restoreService(database = target.database, gate = gate).restore(actor = admin, bundleFile = bundle)
                    }.exceptionOrNull()
                (failure is RestoreBusyException) shouldBe true
                countRows(database = target.database, table = "member") shouldBe 0L
                gate.isClosed shouldBe false

                val patient = MaintenanceGate(drainTimeout = 30.seconds)
                patient.tryEnterBackground() shouldBe true
                val released = AtomicBoolean(false)
                val releaser =
                    thread {
                        Thread.sleep(150)
                        released.set(true)
                        patient.exitBackground()
                    }
                restoreService(database = target.database, gate = patient, afterTableRestored = { released.get() shouldBe true })
                    .restore(actor = admin, bundleFile = bundle)
                releaser.join()
                countRows(database = target.database, table = "member") shouldBe 1L
            } finally {
                target.close()
            }
        }

        test("an audited write of another thread is refused during the restore, the restore's own writes are not") {
            val target = newWaveDatabase(postgres)
            try {
                // The recorder asks the shared gate.
                var otherThread: Throwable? = null
                restoreService(database = target.database, gate = MaintenanceGate.shared, afterTableRestored = { table ->
                    if (table == "member") {
                        thread {
                            otherThread =
                                runCatching { recordAudit(database = target.database, actor = admin, note = "intruder") }.exceptionOrNull()
                        }.join()
                    }
                }).restore(actor = admin, bundleFile = bundle)
                (otherThread is ServiceBusyException) shouldBe true
                countRows(database = target.database, table = "audit_log_entry") shouldBe 1L
                MaintenanceGate.shared.isClosed shouldBe false
                recordAudit(database = target.database, actor = admin, note = "afterwards")
            } finally {
                target.close()
            }
        }
    })
