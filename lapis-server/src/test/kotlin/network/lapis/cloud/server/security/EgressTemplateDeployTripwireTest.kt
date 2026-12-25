package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.security.MessageDigest

private fun deployDir(): File = listOf(File("../deploy"), File("deploy")).first { it.isDirectory }

private fun sha256(file: File): String =
    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

/** Lines that are not comments and not blank. */
private fun activeLines(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

/** The block of one compose service (from `  name:` to the next two-space-indented key). */
private fun serviceBlock(
    compose: String,
    name: String,
): String {
    val lines = compose.lines()
    val start = lines.indexOfFirst { it == "  $name:" }
    check(start >= 0) { "service $name not found" }
    val end = (start + 1 until lines.size).firstOrNull { Regex("""^ {2}[A-Za-z0-9_-]+:""").containsMatchIn(lines[it]) } ?: lines.size
    return lines.subList(start, end).filter { !it.trim().startsWith("#") }.joinToString("\n")
}

/**
 * Wave "Sprecher ohne Zuschnitt" -- the stream template (deploy/egress-template) is a stock fork of livekit/egress v1.13.0 template-default plus one
 * CSS file. These checks keep the fork honest (unchanged upstream files, one CSS import, prefixed selectors, no Lapis overlay in the stream), keep
 * the compose and egress.yaml wiring consistent and keep the new service hardened and loopback-only. No Docker or Node is needed here; the build
 * and the geometry are covered by the `egress-template` CI job.
 */
class EgressTemplateDeployTripwireTest :
    FunSpec({
        val deploy = deployDir()
        val template = File(deploy, "egress-template")

        test(
            "egress.yaml.template has an active template_base on loopback with the port variable, and no stale 'do not uncomment' advice",
        ) {
            val text = File(deploy, "example/egress.yaml.template").readText()
            activeLines(text).filter { it.startsWith("template_base:") } shouldBe
                listOf("template_base: http://127.0.0.1:\${LAPIS_EGRESS_TEMPLATE_PORT}/")
            text.lowercase() shouldNotContain "do not uncomment"
        }

        test("render-secrets.sh substitutes the template port and defaults it for old .env files") {
            val text = File(deploy, "example/render-secrets.sh").readText()
            text shouldContain "\${LAPIS_EGRESS_TEMPLATE_PORT}' \\\n  < egress.yaml.template"
            text shouldContain ": \"\${LAPIS_EGRESS_TEMPLATE_PORT:=7990}\""
        }

        test("local egress.yaml reaches the template over the compose network") {
            activeLines(File(deploy, "local/egress.yaml").readText()).filter { it.startsWith("template_base:") } shouldBe
                listOf("template_base: http://egress-template:8080/")
        }

        test("production compose: egress-template is loopback-only, hardened, built locally and gates egress") {
            val compose = File(deploy, "example/docker-compose.yml").readText()
            val block = serviceBlock(compose = compose, name = "egress-template")
            block shouldContain "context: ../egress-template"
            block shouldContain "image: lapis-cloud-egress-template:"
            block shouldContain "read_only: true"
            block shouldContain "- ALL"
            block shouldContain "no-new-privileges:true"
            block shouldContain "healthcheck:"
            block shouldNotContain "network_mode"
            val ports =
                Regex(
                    """- "([^"]+)"""",
                ).findAll(block.substringAfter("ports:").substringBefore("networks:")).map { it.groupValues[1] }.toList()
            ports shouldBe listOf("127.0.0.1:\${LAPIS_EGRESS_TEMPLATE_PORT:-7990}:8080")
            block shouldNotContain "7980"
            val egress = serviceBlock(compose = compose, name = "egress")
            egress shouldContain "egress-template:\n        condition: service_healthy"
            egress shouldContain "network_mode: host"
        }

        test("local compose: egress-template publishes nothing, is hardened and gates egress") {
            val compose = File(deploy, "local/docker-compose.yml").readText()
            val block = serviceBlock(compose = compose, name = "egress-template")
            block shouldNotContain "ports:"
            block shouldContain "read_only: true"
            block shouldContain "- ALL"
            block shouldContain "no-new-privileges:true"
            serviceBlock(compose = compose, name = "egress") shouldContain "egress-template:\n        condition: service_healthy"
        }

        test("Dockerfile pins both base images by digest and the pnpm version, installs from the frozen lockfile") {
            val text = File(template, "Dockerfile").readText()
            val froms = text.lines().filter { it.startsWith("FROM ") }
            froms.size shouldBe 2
            froms.forEach { it shouldContain "@sha256:" }
            text shouldNotContain ":latest"
            text shouldContain "pnpm@9.15.9"
            text shouldContain "pnpm install --frozen-lockfile --ignore-scripts"
            text shouldContain "USER nginx"
            text shouldContain "EXPOSE 8080"
            File(template, "nginx.conf").readText() shouldContain "listen 8080;"
        }

        test("upstream files are byte-identical to livekit/egress v1.13.0 template-default (pinned SHA-256)") {
            val pinned =
                mapOf(
                    "LICENSE" to "c71d239df91726fc519c6eb72d318ec65820627232b2f796219e87dcf35d0ab4",
                    "index.html" to "07f6d4f6f18a7f0835c59bef0918625d40216373525e692f97b995cd273a663a",
                    "vite.config.ts" to "755bf305dc1b3cf7d44f2082862d2bac79a7b209a85e35197ae2d4779ac814cb",
                    "src/Room.tsx" to "ecde5ab888332c3cf1f8b71472dcfc85d1ba08c9d4193b389efbf554c78c0afe",
                    "src/SpeakerLayout.tsx" to "d31a7b5f63e32cba49151d27b718b1d868b5cc12ef8fe5754106c4efc0b830bf",
                    "src/SingleSpeakerLayout.tsx" to "71e42bb0c3091a181fcb4ffdffc24a533add26585edfb94700438670f1894d13",
                    "src/index.tsx" to "1e1b4ce9faa384fcdc2d776ea14d5508a6fe11f728c5fa5ddb1baf3aea6deb29",
                    "src/common.ts" to "20e0f2f65240568fb5861f7028df5ac9a21a86bf48b1636096b97ec532928416",
                    "src/App.css" to "957a7f532e798264aa43b604d0e651b318a2556c2589fced314bdfc845bbbbc8",
                    "src/index.css" to "2e0c00a27757290f6f29598b19aa3f7c41a0d794ebb4289180274a796dc9095e",
                    "src/vite-env.d.ts" to "65996936fbb042915f7b74a200fcdde7e410f32a669b1ab9597cfaa4b0faddb5",
                )
            pinned.forEach { (path, hash) -> path to sha256(File(template, path)) shouldBe (path to hash) }
        }

        // Dependabot wave 2026-12-25: package.json and pnpm-lock.yaml are no longer upstream's. Only the build and lint toolchain moved (vite,
        // typescript-eslint, pnpm overrides as security floors); the runtime dependencies that end up in the bundle are upstream's. The hashes
        // make every further change a deliberate one: after a dependency fix, check with osv.dev, rebuild, run the template tests, re-pin.
        test("package.json and pnpm-lock.yaml: pinned, runtime dependencies resolve exactly as upstream v1.13.0") {
            val pinned =
                mapOf(
                    "package.json" to "9d799c70772fffc810518df4dc716f5a971b4a7cade33b4324d2c8e5e1c48b4d",
                    "pnpm-lock.yaml" to "2f5d035ab5e7298aa0c90547c5bcf403638abdd06f78a55d76b9a7beafdd3673",
                )
            pinned.forEach { (path, hash) -> path to sha256(File(template, path)) shouldBe (path to hash) }
            // The importer's `dependencies` block of the lockfile (specifier and resolved version of every runtime dependency), as upstream.
            val runtime =
                File(template, "pnpm-lock.yaml").readText().substringAfter("    dependencies:\n").substringBefore("    devDependencies:\n")
            val digest = MessageDigest.getInstance("SHA-256").digest(runtime.toByteArray()).joinToString("") { "%02x".format(it) }
            digest shouldBe "f83ad4180b5e466d4b8cbc187160a8545cdf62a4e2d5bda4858fee858d9058bd"
        }

        test("App.tsx differs from upstream only by the one CSS import line") {
            val app = File(template, "src/App.tsx").readText()
            app.lines().count { it == "import './lapis-overrides.css';" } shouldBe 1
            val stripped = app.lines().filter { it != "import './lapis-overrides.css';" }.joinToString("\n")
            val digest = MessageDigest.getInstance("SHA-256").digest(stripped.toByteArray()).joinToString("") { "%02x".format(it) }
            digest shouldBe "cd1f168c69c0f570f84092c3c7ac2491286de4671555f74e7c63c9555d5e2f58"
        }

        test("NOTICE names the upstream tag, commit and licence; the licence file exists") {
            val notice = File(template, "NOTICE.adoc").readText()
            notice shouldContain "v1.13.0"
            notice shouldContain "7d3572a0bf1959cbbc452f5ba390b6a90b7dc249"
            notice shouldContain "Apache"
            File(template, "LICENSE").readText() shouldContain "Apache License"
        }

        test("override CSS: every rule is scoped to the focus layout, nothing hides, imports or fetches") {
            val css = File(template, "src/lapis-overrides.css").readText().replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            val selectors = Regex("""([^{}]+)\{""").findAll(css).map { it.groupValues[1].trim() }.toList()
            (selectors.isNotEmpty()) shouldBe true
            selectors.forEach { it.startsWith(".roomContainer .lk-focus-layout") shouldBe true }
            css shouldNotContain "display"
            css shouldNotContain "@import"
            css shouldNotContain "url("
        }

        test("the template source has no Lapis overlay, timer or hand mark and no network call of its own") {
            val own =
                File(template, "src")
                    .walkTopDown()
                    .filter { it.isFile }
                    .joinToString("\n") { it.readText() }
                    .lowercase()
            listOf("timer", "reaction", "raisedhand", "handraise", "xmlhttprequest").forEach { own shouldNotContain it }
            Regex("""\bfetch\(""").containsMatchIn(own) shouldBe false
        }
    })
