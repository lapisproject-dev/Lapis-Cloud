package network.lapis.cloud.server.http

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

private fun mainDir(): File =
    listOf(File("src/main/kotlin/network/lapis/cloud/server"), File("lapis-server/src/main/kotlin/network/lapis/cloud/server"))
        .first { it.isDirectory }
        .absoluteFile

/** V1.9.392 -- the wiring rules of the request path, read from the sources. */
class RequestOffloadTripwireTest :
    FunSpec({
        val main = mainDir()

        fun codeLines(file: File): List<String> =
            file
                .readLines()
                .map { it.trim() }
                .filterNot { it.isEmpty() || it.startsWith("*") || it.startsWith("/") }

        test("the module installs the offload exactly once, directly after the RPC error sanitizer") {
            val lines = codeLines(File(main, "Application.kt"))
            lines.count { it == "installRequestOffload()" } shouldBe 1
            val sanitizer = lines.indexOf("installRpcErrorSanitizer()")
            lines[sanitizer + 1] shouldBe "installRequestOffload()"
        }

        test("the dispatcher is bounded and no new thread pool is created") {
            val source = codeLines(File(main, "http/RequestOffload.kt")).joinToString("\n")
            source shouldContain "Dispatchers.IO.limitedParallelism("
            source shouldNotContain "newFixedThreadPool"
        }

        test("the engine is only built by lapisEmbeddedServer") {
            codeLines(File(main, "Application.kt")).joinToString("\n") shouldContain "lapisEmbeddedServer(module = Application::module)"
            main
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name != "LapisEngine.kt" }
                .filter { file -> codeLines(file).any { Regex("""(?<![A-Za-z])embeddedServer\(""").containsMatchIn(it) } }
                .map { it.name }
                .toList()
                .shouldBeEmpty()
        }
    })
