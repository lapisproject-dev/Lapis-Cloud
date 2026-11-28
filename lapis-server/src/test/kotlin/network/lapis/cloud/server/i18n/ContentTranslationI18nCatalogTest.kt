package network.lapis.cloud.server.i18n

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Welle V1.9.344 "Uebersetzung im Editor, in den Einstellungen und auf den oeffentlichen Seiten" -- i18n guard: every new msgid is in
 * `messages.pot` and in all seven language catalogs, translated (not blank), with every `%N` placeholder of the German text. Lives in
 * `lapis-server` because `jsTest` has no file system.
 */
class ContentTranslationI18nCatalogTest :
    FunSpec({
        val newMsgids =
            listOf(
                "Der öffentliche Text dieser Veranstaltung (Titel, Kurztext, Beschreibung, Bildbeschreibung) darf beim Aufruf in einer anderen Sprache an den Übersetzungsdienst des Betreibers gesendet werden. Übersetzte Texte sind als maschinell übersetzt gekennzeichnet. Ort, Preis, Datum und Links werden nie gesendet.",
                "Wirkt nur bei öffentlichen Veranstaltungen.",
                "Beim Speichern werden die gespeicherten Übersetzungen gelöscht.",
                "Automatische Übersetzung anbieten",
                "Übersetzung öffentlicher Inhalte",
                "Wenn eingeschaltet, kann der Autor einer öffentlichen Veranstaltung erlauben, dass deren öffentlicher Text (Titel, Kurztext, Beschreibung, Bildbeschreibung) beim Aufruf in einer anderen Sprache maschinell übersetzt wird. Dazu wird der Text an den vom Betreiber eingerichteten Übersetzungsdienst gesendet (Auftragsverarbeitung nach Art. 28 DSGVO). Übersetzte Texte sind als maschinell übersetzt (KI) gekennzeichnet (Art. 50 KI-Verordnung). Ohne die Einwilligung des Autors wird nichts gesendet; Ort, Preis, Datum und Links nie. Ausschalten stoppt die Übermittlung sofort; gespeicherte Übersetzungen werden nach spätestens etwa 90 Sekunden nicht mehr angezeigt.",
                "Automatische Übersetzung öffentlicher Veranstaltungen erlauben",
                "Der Betreiber hat keinen Übersetzungsdienst eingerichtet. Die Einstellung wirkt erst danach.",
                "Die automatische Übersetzung öffentlicher Veranstaltungen ist erlaubt.",
                "Die automatische Übersetzung öffentlicher Veranstaltungen ist ausgeschaltet.",
            )

        test("messages.pot carries every msgid of the translation UI") {
            val pot = parseCatalog(CATALOG_DIR.resolve("messages.pot"))
            newMsgids.forEach { (pot.containsKey(it)) shouldBe true }
        }

        CATALOG_LANGUAGES.forEach { lang ->
            test("messages-$lang.po translates every msgid of the translation UI and keeps its placeholders") {
                val catalog = parseCatalog(CATALOG_DIR.resolve("messages-$lang.po"))
                newMsgids.forEach { msgid ->
                    val translated = catalog.getValue(msgid)
                    translated.isNotBlank() shouldBe true
                    Regex("""%\d""").findAll(msgid).map { it.value }.toSet().forEach { placeholder ->
                        (translated.contains(placeholder)) shouldBe true
                    }
                }
            }
        }
    })
