package network.lapis.cloud.server.i18n

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File

/** V1.9.365 -- the video bubble texts: every msgid in all seven catalogs and the template, non-empty, `%n` kept, not gendered, and used by the client source. */
class EncounterVideoBubbleI18nCatalogTest :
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
                "encounter/EncounterControlBar.kt",
            )

        val msgids =
            listOf(
                "Ihre Kamera ist jetzt an – sichtbar nur für die Personen an diesem Tisch.",
                "Ihre Kamera ist aus.",
                "Die Kamera konnte nicht gestartet werden. Bitte erlauben Sie den Kamerazugriff in Ihrem Browser.",
                "Die Kamera wird gerade von einem anderen Programm benutzt. Bitte schließen Sie es und versuchen Sie es erneut.",
                "Es wurde keine Kamera gefunden.",
                "Ihre Kamera liefert kein ausreichend kleines Bild. Die Videoblase ist mit diesem Gerät nicht möglich.",
                "Die Kamera konnte nicht gestartet werden.",
                "Tisch %1, Platz %2, Ihr Platz, Ihre Kamera ist an",
                "Tisch %1, Platz %2, besetzt, %3, Videobild an",
                "Videoblasen sperren",
                "Videoblasen sind in diesem Raum jetzt gesperrt.",
                "Videoblasen an Tischen erlauben",
                "Nur für Räume mit höchstens %1 Teilnehmenden. Die Kamera bleibt aus, bis jemand am Tisch sie selbst einschaltet.",
                "Kann nur bei geschlossenem Raum eingeschaltet werden.",
                "Kamera an",
                "Kamera aus",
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
