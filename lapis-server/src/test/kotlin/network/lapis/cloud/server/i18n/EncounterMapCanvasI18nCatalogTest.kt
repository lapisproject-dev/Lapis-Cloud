package network.lapis.cloud.server.i18n

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Welle V1.9.360 (encounter room stage 3, wave 3: canvas map) -- i18n guard in the style of [EncounterMapJumpI18nCatalogTest]: the four
 * msgids of the "Kartendarstellung" switch are in `messages.pot` and in all seven language catalogs, translated (not blank), and none of the
 * German texts is gendered. The translations are model-written, not reviewed by a native speaker.
 */
class EncounterMapCanvasI18nCatalogTest :
    FunSpec({
        val newMsgids =
            listOf(
                "Kartendarstellung: Grafisch",
                "Kartendarstellung: Einfach",
                "Grafische Karte auf diesem Gerät nicht verfügbar",
                "Grafische Karte ist wegen reduzierter Bewegung aus",
            )

        test("messages.pot carries every msgid of the map display switch") {
            val pot = parseCatalog(CATALOG_DIR.resolve("messages.pot"))
            newMsgids.forEach { (pot.containsKey(it)) shouldBe true }
        }

        CATALOG_LANGUAGES.forEach { lang ->
            test("messages-$lang.po translates every msgid of the map display switch") {
                val catalog = parseCatalog(CATALOG_DIR.resolve("messages-$lang.po"))
                newMsgids.forEach { msgid ->
                    val translated = catalog.getValue(msgid)
                    translated.isNotBlank() shouldBe true
                    (translated != msgid) shouldBe true
                }
            }
        }

        test("none of the German texts of the map display switch is gendered") {
            val gendered = Regex("""\p{L}[*:_/]innen|\p{L}[*:_/]in\b|\*innen|:innen|_innen|/innen""")
            newMsgids.filter { gendered.containsMatchIn(it) } shouldBe emptyList()
        }
    })
