<!-- Working draft for the website help page "Machine translation of events" (English). NOT yet part of the website: the help pages live in the
website repository cloud.lapisproject.dev (src/content/help/) and pass their own review and security gates there. HelpTopics.available is
deliberately unchanged, so no link points to this page yet. -->

# Offering an event in other languages

Lapis Cloud can show the public text of an event in the visitor's language. A machine translation (an AI model) produces it on demand. This page
explains who decides what.

## Who decides

1. **The operator** of your Lapis Cloud sets up a translation service. Without it, nothing happens.
2. **The administration** switches the translation on for the organisation: page *Organisation*, section *Allgemein*, switch *Automatische
   Übersetzung öffentlicher Veranstaltungen erlauben*. It is off by default. The notice above the switch says what is sent and to whom.
3. **You, as the author of an event**, tick *Automatische Übersetzung anbieten* in the event form (below *Sichtbarkeit*). It is off for every event.

Only when all three agree is a text sent to the translation service.

## What is sent, what is shown

* Sent: title, short text, description and picture description of **public** events. Place, price, date and links are never sent.
* Shown: a visitor who opens the page with `?lang=fr` (or follows the language switch) sees the translated text. It is marked
  *Machine-translated (AI)* directly above the heading, with a link to the original text.
* A translation takes a moment the first time. Until it is ready the page shows the original and says that the translation is being
  prepared; reload the page a little later.

## Withdrawing

Untick the box and save: the stored translations of that event are deleted at once. If the administration switches the translation off, nothing
is sent any more and stored translations are no longer shown. Copies of an event and imported events start without consent.

## Good to know

* The translation is produced by a machine and can contain mistakes; it is marked as such.
* For a series the consent applies to the scope chosen when saving.
