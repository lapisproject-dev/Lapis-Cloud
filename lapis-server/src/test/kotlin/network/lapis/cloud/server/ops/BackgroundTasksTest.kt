package network.lapis.cloud.server.ops

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class BackgroundTasksTest :
    FunSpec({
        fun pollerTask(
            name: String,
            ticks: AtomicInteger = AtomicInteger(),
        ): Triple<ManagedPoller, kotlinx.coroutines.Job, AtomicInteger> {
            val scope = pollerScope(name)
            val liveness = PollerLiveness(name = name, expectedInterval = { 20.milliseconds })
            lateinit var task: ManagedPoller
            var job: kotlinx.coroutines.Job? = null
            task = ManagedPoller(taskName = name, scope = scope, liveness = liveness) { job?.cancel() }
            job = scope.launchPollerLoop(liveness = liveness, interval = { 20.milliseconds }) { ticks.incrementAndGet() }
            return Triple(task, job, ticks)
        }

        test("stopAll stops and joins real loops, runs the phases in order and is idempotent") {
            val order = CopyOnWriteArrayList<String>()
            val tasks = BackgroundTasks()
            val (a, jobA, _) = pollerTask("A")
            val (b, jobB, _) = pollerTask("B")
            tasks.register(a)
            tasks.register(b)
            tasks.registerDrain(name = "mail") { order += "drain" }
            tasks.afterStop(name = "transport") { order += "after" }
            val report = tasks.stopAll()
            report.notFinishedInTime shouldBe emptyList()
            jobA.isCompleted shouldBe true
            jobB.isCompleted shouldBe true
            order.toList() shouldContainExactly listOf("drain", "after")
            tasks.stopAll().notFinishedInTime shouldBe emptyList()
            order.size shouldBe 2
        }

        test("a task that cannot be interrupted is named in the report and does not block longer than the limits") {
            val tasks = BackgroundTasks(pollerJoinLimit = 500.milliseconds, drainLimit = 500.milliseconds)
            val stuck =
                object : ManagedBackgroundTask {
                    override val taskName = "StuckTask"
                    override val liveness: PollerLiveness? = null

                    override fun stop() = Unit

                    override suspend fun awaitTermination() {
                        delay(30.seconds)
                    }
                }
            tasks.register(stuck)
            tasks.registerDrain(name = "SlowDrain") { delay(30.seconds) }
            var report: StopReport? = null
            val took = measureTime { report = tasks.stopAll() }
            report!!.notFinishedInTime shouldContainExactly listOf("StuckTask", "SlowDrain")
            (took < 5.seconds) shouldBe true
        }

        test("liveness lists only the registered tasks that have one") {
            val tasks = BackgroundTasks()
            val (a, _, _) = pollerTask("A")
            tasks.register(a)
            tasks.register(
                object : ManagedBackgroundTask {
                    override val taskName = "NoLiveness"
                    override val liveness: PollerLiveness? = null

                    override fun stop() = Unit

                    override suspend fun awaitTermination() = Unit
                },
            )
            tasks.liveness().map { it.name } shouldContainExactly listOf("A")
            tasks.stopAll()
        }

        test("a failing after-stop action does not prevent the others") {
            val tasks = BackgroundTasks()
            val ran = AtomicInteger()
            tasks.afterStop(name = "bad") { error("boom") }
            tasks.afterStop(name = "good") { ran.incrementAndGet() }
            tasks.stopAll()
            ran.get() shouldBe 1
            runBlocking { delay(1) }
            ran.get() shouldNotBe 0
        }
    })
