package network.lapis.cloud.server.i18n

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Welle V1.9.359 (encounter room stage 3: jump targets, tables, overview) -- i18n guard in the style of [EncounterMapI18nCatalogTest]: every
 * new msgid is in `messages.pot` and in all seven language catalogs, translated (not blank), keeps every `%N` placeholder of the German text,
 * and none of the German texts is gendered. The standing table and the long table of the map are NOT the "Tisch" of the seating order: the
 * glossary pins "Stehtisch" and "Tafel".
 */
class EncounterMapJumpI18nCatalogTest :
    FunSpec({
        val newMsgids =
            listOf(
                "Gehe zu …",
                "Eingang",
                "Mitte",
                "Stehtisch %1",
                "Tafel %1",
                "Sie stehen jetzt am Eingang.",
                "Sie stehen jetzt am Podium.",
                "Sie stehen jetzt in der Mitte.",
                "Sie stehen jetzt an Stehtisch %1.",
                "Sie stehen jetzt an Tafel %1.",
                "Dort ist gerade kein Platz frei. Wählen Sie einen anderen Ort.",
                "Auf der offenen Fläche der Karte ist nichts vertraulich.",
                "Übersicht in der Leiste zeigen",
                "Auf schmalen Bildschirmen wird die Übersicht nicht in der Leiste gezeigt.",
            )
        // reused from earlier waves; they must still be there
        val reused = listOf("Podium", "Kanzel", "Karte öffnen", "Einen Moment bitte, gleich können Sie wieder springen.")

        test("messages.pot carries every msgid of the jump targets") {
            val pot = parseCatalog(CATALOG_DIR.resolve("messages.pot"))
            (newMsgids + reused).forEach { (pot.containsKey(it)) shouldBe true }
        }

        test("the four anchor sentences of the old buttons are gone from every catalog (nothing uses them any more)") {
            val old = listOf("Zum Eingang", "Zur Mitte", "Zum Podium", "Zur Kanzel")
            val pot = parseCatalog(CATALOG_DIR.resolve("messages.pot"))
            old.forEach { (pot.containsKey(it)) shouldBe false }
            CATALOG_LANGUAGES.forEach { lang ->
                val catalog = parseCatalog(CATALOG_DIR.resolve("messages-$lang.po"))
                old.forEach { (catalog.containsKey(it)) shouldBe false }
            }
        }

        CATALOG_LANGUAGES.forEach { lang ->
            test("messages-$lang.po translates every msgid of the jump targets and keeps its placeholders") {
                val catalog = parseCatalog(CATALOG_DIR.resolve("messages-$lang.po"))
                (newMsgids + reused).forEach { msgid ->
                    val translated = catalog.getValue(msgid)
                    translated.isNotBlank() shouldBe true
                    Regex("""%\d""").findAll(msgid).map { it.value }.toSet().forEach { placeholder ->
                        (translated.contains(placeholder)) shouldBe true
                    }
                }
            }
        }

        test("none of the German texts of the jump targets is gendered") {
            val gendered = Regex("""\p{L}[*:_/]innen|\p{L}[*:_/]in\b|\*innen|:innen|_innen|/innen""")
            newMsgids.filter { gendered.containsMatchIn(it) } shouldBe emptyList()
        }
    })
