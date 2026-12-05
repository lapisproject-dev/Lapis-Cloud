<!-- Arbeitsentwurf fuer die Hilfeseite "Maschinelle Uebersetzung von Veranstaltungen" (Deutsch). Noch NICHT Teil der Webseite: die Hilfeseiten liegen im
Webseiten-Repository cloud.lapisproject.dev (src/content/help/) und durchlaufen dort eigene Review- und Security-Gates. HelpTopics.available bleibt bewusst
unveraendert, damit kein Link auf diese Seite zeigt. -->

# Eine Veranstaltung in weiteren Sprachen anbieten

Lapis Cloud kann den öffentlichen Text einer Veranstaltung in der Sprache der Besucher zeigen. Eine maschinelle Übersetzung (ein KI-Modell) erzeugt
ihn bei Bedarf. Diese Seite erklärt, wer was entscheidet.

## Wer entscheidet

1. **Der Betreiber** Ihrer Lapis Cloud richtet einen Übersetzungsdienst ein. Ohne ihn geschieht nichts.
2. **Die Administration** schaltet die Übersetzung für die Organisation ein: Seite *Organisation*, Abschnitt *Allgemein*, Schalter *Automatische
   Übersetzung öffentlicher Veranstaltungen erlauben*. Er ist standardmäßig aus. Der Hinweis über dem Schalter sagt, was an wen gesendet wird.
3. **Sie als Autor einer Veranstaltung** haken im Formular *Automatische Übersetzung anbieten* an (unter *Sichtbarkeit*). Bei jeder Veranstaltung
   ist das zunächst aus.

Erst wenn alle drei zustimmen, wird ein Text an den Übersetzungsdienst gesendet.

## Was gesendet und was gezeigt wird

* Gesendet: Titel, Kurztext, Beschreibung und Bildbeschreibung **öffentlicher** Veranstaltungen. Ort, Preis, Datum und Links werden nie gesendet.
* Gezeigt: Wer die Seite mit `?lang=fr` öffnet (oder den Sprachumschalter nutzt), sieht den übersetzten Text. Er ist direkt über der Überschrift
  mit *Maschinell übersetzt (KI)* gekennzeichnet, mit einem Link zum Originaltext.
* Beim ersten Mal dauert eine Übersetzung einen Moment. Bis sie fertig ist, zeigt die Seite das Original und sagt, dass die Übersetzung
  vorbereitet wird; laden Sie die Seite etwas später neu.

## Widerrufen

Haken entfernen und speichern: Die gespeicherten Übersetzungen dieser Veranstaltung werden sofort gelöscht. Schaltet die Administration die
Übersetzung aus, wird nichts mehr gesendet, und gespeicherte Übersetzungen werden nicht mehr angezeigt. Kopien und Importe
beginnen ohne Einwilligung.

## Gut zu wissen

* Die Übersetzung stammt von einer Maschine und kann Fehler enthalten; sie ist entsprechend gekennzeichnet.
* Bei Serien gilt die Zustimmung für die beim Speichern gewählte Reichweite.
