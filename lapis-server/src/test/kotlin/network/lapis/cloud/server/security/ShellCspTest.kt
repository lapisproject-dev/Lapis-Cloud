package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.security.MessageDigest
import java.util.Base64

class ShellCspTest :
    FunSpec({
        fun indexHtml(): String {
            val candidates =
                listOf(
                    File("../lapis-client/src/jsMain/resources/index.html"),
                    File("lapis-client/src/jsMain/resources/index.html"),
                )
            return candidates.first { it.exists() }.readText()
        }

        fun hash(script: String) =
            "'sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(script.toByteArray())) + "'"

        test("only executable inline scripts are hashed: not src, not JSON, not comments") {
            val html =
                """
                <!-- <script>commented()</script> -->
                <script type="application/json" id="x">{"a":1}</script>
                <script type="text/javascript" src="main.bundle.js"></script>
                <script>var a = 1;</script>
                <SCRIPT type="module">import x from 'y';</SCRIPT>
                <script>var a = 1;</script>
                """.trimIndent()
            ShellCsp.inlineScriptHashes(html) shouldBe listOf(hash("var a = 1;"), hash("import x from 'y';"))
        }

        test("the real shell: the theme pre-script is covered by a hash and nothing executable is left out") {
            val html = indexHtml()
            val hashes = ShellCsp.inlineScriptHashes(html)
            hashes shouldHaveSize 1
            val script = Regex("<script>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(html)!!.groupValues[1]
            hashes.single() shouldBe hash(script)
        }

        test("livekit origins: wss gets its https twin, injection attempts and paths are dropped") {
            ShellCsp.livekitOrigins("wss://lk.example.org:7880") shouldBe listOf("wss://lk.example.org:7880", "https://lk.example.org:7880")
            ShellCsp.livekitOrigins("ws://localhost:7880") shouldBe listOf("ws://localhost:7880", "http://localhost:7880")
            ShellCsp.livekitOrigins("wss://a.example;script-src *").shouldBeEmpty()
            ShellCsp.livekitOrigins("wss://a.example b.example").shouldBeEmpty()
            ShellCsp.livekitOrigins("wss://a.example/'x").shouldBeEmpty()
            ShellCsp.livekitOrigins("wss://a.example/path").shouldBeEmpty()
            ShellCsp.livekitOrigins("wss://user@a.example").shouldBeEmpty()
            ShellCsp.livekitOrigins("javascript:alert(1)").shouldBeEmpty()
            ShellCsp.livekitOrigins(null).shouldBeEmpty()
            ShellCsp.livekitOrigins("  ").shouldBeEmpty()
        }

        test("default: the safe directives are enforced, the full policy is report-only") {
            val policy = ShellCsp.build(livekitUrl = "wss://lk.example.org", scriptHashes = listOf("'sha256-abc'"), enforceFull = false)
            policy.enforced shouldBe "frame-ancestors 'none'; base-uri 'none'; object-src 'none'"
            val full = policy.reportOnly!!
            full shouldContain "script-src 'self' 'wasm-unsafe-eval' 'sha256-abc'"
            full shouldContain "connect-src 'self' blob: wss://lk.example.org https://lk.example.org"
            full shouldContain "worker-src 'self' blob:"
            full shouldContain "style-src 'self' 'unsafe-inline'"
            full shouldNotContain "'unsafe-eval'"
            // 'unsafe-inline' only ever appears for styles
            Regex("script-src[^;]*").find(full)!!.value shouldNotContain "unsafe-inline"
        }

        test("enforcing: the full policy becomes the enforced one and report-only disappears") {
            val policy = ShellCsp.build(livekitUrl = null, scriptHashes = emptyList(), enforceFull = true)
            policy.reportOnly shouldBe null
            policy.enforced shouldContain "default-src 'self'"
            policy.enforced shouldContain "frame-ancestors 'none'"
        }
    })
