package network.lapis.cloud.server.clientversion

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.theme.repoFile

/** V1.9.398 -- source guards for the accessibility wave: one focus ring, a scoped print rule, `<html lang>`, no new `javascript:` links. */
class ClientFocusPrintLangTripwireTest :
    FunSpec({
        val clientSources =
            repoFile("lapis-client/src/jsMain/kotlin/network/lapis/cloud/client")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()

        fun codeLines(text: String): List<String> =
            text.lines().filterNot {
                val t = it.trim()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }

        test("index.html has no unconditional print rule that hides the page") {
            val index = repoFile("lapis-client/src/jsMain/resources/index.html").readText()
            Regex("""body\s*\*\s*\{\s*visibility\s*:\s*hidden""").containsMatchIn(index) shouldBe false
            index.contains("""<html lang="de">""") shouldBe true
        }

        test("no focus-visible rule paints the ring with a gold token directly; only --lapis-focus-ring") {
            val css =
                repoFile("lapis-client/src/jsMain/resources/theme.css")
                    .readText()
                    .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            val offenders =
                Regex("""([^{}]+)\{([^{}]*)}""")
                    .findAll(css)
                    .filter { it.groupValues[1].contains(":focus-visible") }
                    .filter { Regex("""outline(-color)?\s*:[^;]*--lapis-fleck""").containsMatchIn(it.groupValues[2]) }
                    .map { it.groupValues[1].trim() }
                    .toList()
            offenders shouldBe emptyList()
        }

        test("every assignment of I18n.language also sets the document language") {
            val offenders =
                clientSources.flatMap { file ->
                    val lines = codeLines(file.readText())
                    lines.indices
                        .filter { Regex("""\bI18n\.language\s*=(?!=)""").containsMatchIn(lines[it]) }
                        .filterNot { index -> lines.drop(index + 1).take(2).any { "applyDocumentLanguage(" in it } }
                        .map { "${file.name}: ${lines[it].trim()}" }
                }
            offenders shouldBe emptyList()
        }

        test("no new javascript: links; the two account-menu entries of App.kt are the open follow-up") {
            // App.kt: "Abmelden" and the entries of the language dropdown (follow-up, see CHANGELOG V1.9.398).
            val allowed = mapOf("App.kt" to 2)
            val found =
                clientSources
                    .associate { file -> file.name to codeLines(file.readText()).count { "javascript:" in it } }
                    .filterValues { it > 0 }
            found shouldBe allowed
        }
    })
