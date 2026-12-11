package network.lapis.cloud.server.i18n

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File

/** V1.9.366 -- the knocking texts: every msgid in all seven catalogs and the template, non-empty, `%n` kept, not gendered, and used by the client source. */
class EncounterKnockI18nCatalogTest :
    FunSpec({
        val clientSrc: File =
            File("../lapis-client/src/jsMain/kotlin/network/lapis/cloud/client")
                .let { if (it.exists()) it else File("lapis-client/src/jsMain/kotlin/network/lapis/cloud/client") }
        val i18nDir: File =
            File("../lapis-client/src/jsMain/resources/modules/i18n")
                .let { if (it.exists()) it else File("lapis-client/src/jsMain/resources/modules/i18n") }
        val languages = listOf("en", "es", "fr", "it", "nl", "pl", "ru")
        val sourceFiles =
            listOf(
                "encounter/EncounterTables.kt",
                "encounter/EncounterRoom.kt",
                "encounter/EncounterSpaceScreen.kt",
                "encounter/EncounterKnock.kt",
            )

        val msgids =
            listOf(
                "Anklopfen",
                "Jetzt setzen",
                "Hereinbitten",
                "Lieber nicht",
                "Angeklopft … noch %1 s",
                "Sie sind willkommen. Noch %1 s.",
                "Sie sind willkommen. Bitte setzen Sie sich jetzt.",
                "Der Tisch ist inzwischen voll.",
                "Gerade keine Antwort vom Tisch. Sie können es gleich noch einmal versuchen.",
                "Erneut möglich in %1 s",
                "%1 möchte sich setzen. Noch %2 s.",
                "Jemand klopft an Ihren Tisch.",
                "Sie haben angeklopft. Bitte warten Sie auf die Antwort.",
                "Bitte warten Sie noch %1 Sekunden, bevor Sie erneut anklopfen.",
                "Sie haben bereits angeklopft.",
                "Antwort gesendet.",
                "Der Tisch ist voll.",
                "Die Anfrage ist nicht mehr offen.",
                "Tisch %1, Platz %2, frei, hier setzen, Anklopfen",
                "Anklopfen an besetzten Tischen",
                "Wer sich an einen besetzten Tisch setzen möchte, fragt vorher. Die Personen am Tisch können hereinbitten oder ablehnen.",
            )

        fun catalog(name: String): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            var id: String? = null
            File(i18nDir, name).forEachLine { raw ->
                val line = raw.trimEnd('\r')
                when {
                    line.startsWith("msgid ") -> id = line.removePrefix("msgid ").trim().removeSurrounding("\"")
                    line.startsWith("msgstr ") && id != null -> {
                        result[id!!] = line.removePrefix("msgstr ").trim().removeSurrounding("\"")
                        id = null
                    }
                }
            }
            return result
        }

        test("every msgid is in all seven catalogs and the template, non-empty, with its placeholders") {
            val problems = mutableListOf<String>()
            languages.forEach { language ->
                val entries = catalog("messages-$language.po")
                msgids.forEach { msgid ->
                    val translated = entries[msgid]
                    when {
                        translated == null -> problems += "$language: missing \"$msgid\""
                        translated.isBlank() -> problems += "$language: empty \"$msgid\""
                        else ->
                            Regex("%\\d").findAll(msgid).forEach {
                                if (!translated.contains(it.value)) {
                                    problems +=
                                        "$language: lost ${it.value} in \"$msgid\""
                                }
                            }
                    }
                }
            }
            val template = catalog("messages.pot")
            msgids.forEach { if (it !in template) problems += "pot: missing \"$it\"" }
            problems.shouldBeEmpty()
        }

        test("no gender marks in the German texts") {
            val gendered = Regex("""\w(\*|:|_|/)innen|\w(\*|:|_|/)in\b""")
            msgids.filter { gendered.containsMatchIn(it) }.shouldBeEmpty()
        }

        test("every listed msgid is used by the client source (the list cannot go stale)") {
            val sources = sourceFiles.joinToString("\n") { File(clientSrc, it).readText() }
            msgids.filter { sources.indexOf("\"${it.replace("\"", "\\\"")}\"") < 0 }.shouldBeEmpty()
            (msgids.size > 15) shouldBe true
        }
    })
