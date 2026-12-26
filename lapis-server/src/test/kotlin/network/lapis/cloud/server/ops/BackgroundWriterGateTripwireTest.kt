package network.lapis.cloud.server.ops

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

/**
 * V1.9.395: a restore is only safe while every background writer honours the [MaintenanceGate]. Source scan: a new `launch` or thread in the
 * server must either go through the gate or be listed here with the reason why it need not.
 */
class BackgroundWriterGateTripwireTest :
    FunSpec({
        val root =
            File("src/main/kotlin").let { if (it.exists()) it else File("lapis-server/src/main/kotlin") }
        val launch = Regex("""(\blaunch\s*[({]|\bthread\(name)""")

        // file -> number of launch sites that go through the gate by hand
        val gated =
            mapOf(
                "conference/RecordingPoller.kt" to 1,
                "mail/newsletter/MailingDeliveryWorker.kt" to 1,
                "mail/outbox/MailOutbox.kt" to 2,
                "push/PushOutboxPoller.kt" to 1,
                "encounter/EncounterProximityCoordinator.kt" to 1,
                "gallery/AttachedImageOrphanSweep.kt" to 1,
                "ops/PollerLoop.kt" to 1,
            )
        val allowed =
            mapOf(
                // one watchdog per running pause feed: restarts an ffmpeg process, writes nothing to the database
                "conference/pausefeed/PauseFeedSupervisor.kt" to 1,
                // in-memory send queue without a database: no write
                "mail/MailDispatcher.kt" to 1,
            )

        fun sites(): Map<String, Int> =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { file ->
                    val lines =
                        file.readLines().filter {
                            val code = it.trim()
                            !code.startsWith("*") &&
                                !code.startsWith("//") &&
                                !code.contains("fun launch") &&
                                !code.contains("launcher.launch(")
                        }
                    file.relativeTo(File(root, "network/lapis/cloud/server")).path.replace('\\', '/') to
                        lines.count { launch.containsMatchIn(it) }
                }.filterValues { it > 0 }

        test("every launch site in the server is gated or listed with a reason") {
            sites() shouldBe gated + allowed
        }

        test("the hand-gated files use the gate") {
            gated.keys
                .filterNot {
                    File(root, "network/lapis/cloud/server/$it").readText().contains("MaintenanceGate") ||
                        it == "ops/PollerLoop.kt"
                }.shouldBeEmpty()
            File(root, "network/lapis/cloud/server/ops/PollerLoop.kt").readText() shouldContain "gate.tryEnterBackground()"
        }

        test("no poller passes a gate of its own to launchPollerLoop") {
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name != "PollerLoop.kt" }
                .filter { file -> file.readLines().any { it.contains("launchPollerLoop(") && it.contains("gate =") } }
                .map { it.name }
                .toList()
                .shouldBeEmpty()
        }
    })
