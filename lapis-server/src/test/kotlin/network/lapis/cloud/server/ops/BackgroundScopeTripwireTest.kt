package network.lapis.cloud.server.ops

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import java.io.File

/**
 * V1.9.390 -- source tripwire for the background-work conventions (see docs/architecture/container-operations.adoc): every background scope comes
 * from `pollerScope`, every poller is registered with `backgroundTasks.register`, and nothing in `ops/` may terminate the process.
 */
class BackgroundScopeTripwireTest :
    FunSpec({
        val mainRoot = File("src/main/kotlin/network/lapis/cloud/server")
        val sources = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

        test("no CoroutineScope(SupervisorJob() outside ops/") {
            val offenders =
                sources
                    .filter { !it.path.contains("/server/ops/") }
                    .filter { Regex("""CoroutineScope\(\s*(kotlinx\.coroutines\.)?SupervisorJob\(\)""").containsMatchIn(it.readText()) }
                    .map { it.name }
            offenders.shouldBeEmpty()
        }

        val application = File(mainRoot, "Application.kt").readText()

        test("no ApplicationStopping hook stops a poller directly any more") {
            Regex("""monitor\.subscribe\(ApplicationStopping\)\s*\{\s*\w+(Poller|Reconciler|Worker)\.stop\(\)""")
                .findAll(application)
                .map { it.value }
                .toList()
                .shouldBeEmpty()
        }

        test("every <name>Poller.start() in Application.kt has a matching backgroundTasks.register(<name>") {
            val started =
                Regex("""(\w+(?:Poller|Reconciler|Worker|Coordinator|Notifier|Enforcer|Broadcaster|Revalidator))\.start\(\)""")
                    .findAll(application)
                    .map { it.groupValues[1] }
                    .toSet()
            val missing = started.filter { !application.contains("backgroundTasks.register($it.managed)") }
            missing.shouldBeEmpty()
        }

        test("nothing in ops/ calls exitProcess or halt") {
            val offenders =
                sources
                    .filter { it.path.contains("/server/ops/") }
                    .filter {
                        Regex("""\bexitProcess\b|\.halt\(""").containsMatchIn(
                            it
                                .readText()
                                .lines()
                                .filterNot { l ->
                                    l.trimStart().startsWith("*") ||
                                        l.trimStart().startsWith("//")
                                }.joinToString("\n"),
                        )
                    }.map { it.name }
            offenders.shouldBeEmpty()
        }
    })
