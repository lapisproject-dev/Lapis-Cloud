package network.lapis.cloud.server.i18n

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * V1.9.355 "record lists open their details on a page of their own" -- i18n guard: every new msgid is in `messages.pot` and in all seven
 * language catalogs, translated, with every `%N` placeholder of the German text, and without gendered forms.
 */
class MasterDetailAllListsI18nCatalogTest :
    FunSpec({
        val newMsgids =
            listOf(
                "Einträge des Prüfprotokolls",
                "%1 Zeilen, %2 automatisch gebucht",
                "Importiert am",
                "Kontoauszug",
                "Kontoauszug-Importe",
                "Nächste offene Zeile",
                "Zeile vom %1",
                "Zeilen",
                "Zeilen des Kontoauszugs",
                "Zur Importübersicht",
                "Nicht verfügbar.",
                "Eintrag nicht gefunden.",
                "Zeile bearbeiten: %1",
                "Lauf vom %1",
                "SEPA-Läufe",
            )
        val gendered = Regex("""[*:_/]innen""")

        test("messages.pot carries every msgid, and none is gendered") {
            val pot = parseCatalog(CATALOG_DIR.resolve("messages.pot"))
            newMsgids.forEach {
                pot.containsKey(it) shouldBe true
                gendered.containsMatchIn(it) shouldBe false
            }
        }

        CATALOG_LANGUAGES.forEach { lang ->
            test("messages-$lang.po translates every msgid and keeps its placeholders") {
                val catalog = parseCatalog(CATALOG_DIR.resolve("messages-$lang.po"))
                newMsgids.forEach { msgid ->
                    val translated = catalog.getValue(msgid)
                    translated.isNotBlank() shouldBe true
                    Regex("""%\d""").findAll(msgid).map { it.value }.toSet().forEach { placeholder ->
                        translated.contains(placeholder) shouldBe true
                    }
                }
            }
        }
    })
