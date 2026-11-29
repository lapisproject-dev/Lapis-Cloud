package network.lapis.cloud.server.routes

import kotlinx.html.UL
import kotlinx.html.a
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.unsafe
import network.lapis.cloud.server.partner.ForeignText
import network.lapis.cloud.server.partner.PartnerEventView
import network.lapis.cloud.server.translation.TranslatableField
import network.lapis.cloud.server.translation.TranslationLanguages
import network.lapis.cloud.server.translation.TranslationOutcome

/**
 * V1.9.245 "Partnerserver P2" -- the ONE place that renders an event of a FOREIGN server on a public page, and therefore the ONE place with an
 * external link (pinned by `PartnerServerTripwireTest`). Everything from the foreign feed is text: it goes through the escaping `kotlinx.html`
 * API (`+text`, attribute setters) and never through `unsafe`; the only `unsafe` is the fixed arrow constant. The link target was validated at
 * parse time AND is validated again by `PartnerEventDisplay.revalidatedUrl` before a view exists.
 *
 * The link opens in the same tab (no `target`), carries `rel="noopener noreferrer external"` and `referrerpolicy="no-referrer"`, the arrow is
 * `aria-hidden` and the words "(externe Seite)" are visually hidden, so no icon is ever the only carrier of meaning (R58).
 */
private const val NAME_MAX_CHARS = 60
private const val EXTERNAL_ARROW_SVG = "&#8599;"

/** "Partnerserver: Name" (direct partner) or "Partnerserver: Name (host) · über Partner" (reached through one). Names are cut to 60 characters. */
internal fun partnerMarkLine(view: PartnerEventView): String {
    val root = ForeignText.ellipsize(text = view.rootName, maxChars = NAME_MAX_CHARS)
    if (view.hops <= 1) return "Partnerserver: $root"
    val origin = ForeignText.ellipsize(text = view.originName ?: view.originHost, maxChars = NAME_MAX_CHARS)
    val withHost = if (view.originName != null) "$origin (${view.originHost})" else origin
    return "Partnerserver: $withHost · über $root"
}

/**
 * [translated] (V1.9.345, T4): the stored machine translation of the title, or `null`. [lang] is the language of the page (the translation's
 * language). The `<li>` carries NO `lang` (the surrounding words are in the page language and the foreign text is marked on the link itself): the
 * title link gets `lang` = the page language when translated, else the language the origin announced, and NO `lang` when that is unknown -- never a
 * guess. Only the title is ever translated; the mark line, date, series sentence and place are shown as received.
 */
internal fun UL.partnerEventItem(
    view: PartnerEventView,
    translated: TranslationOutcome? = null,
    lang: PublicLanguage? = null,
) {
    val translatedTitle = if (translated?.translated == true && lang != null) translated.fields[TranslatableField.TITLE] else null
    val announced = view.sourceLang?.takeIf { it in TranslationLanguages.SUPPORTED }
    li(classes = "public-event public-event--partner") {
        a(href = view.url) {
            attributes["rel"] = "noopener noreferrer external"
            attributes["referrerpolicy"] = "no-referrer"
            if (announced != null) attributes["hreflang"] = announced
            if (translatedTitle != null && lang != null) {
                attributes["lang"] = lang.code
            } else if (announced != null) {
                attributes["lang"] = announced
            }
            +(translatedTitle ?: view.title)
        }
        if (translatedTitle != null && lang != null) {
            span(classes = "mt-tag") {
                attributes["lang"] = lang.code
                +PublicChrome.stringsFor(lang).mtTag
            }
        }
        span {
            attributes["aria-hidden"] = "true"
            unsafe { +EXTERNAL_ARROW_SVG }
        }
        span(classes = "visually-hidden") { +"(externe Seite)" }
        span(classes = "section-note") {
            +" · ${germanDate(view.startsAtWall)}, ${germanTime(view.startsAtWall)} Uhr"
        }
        val recurrence = view.recurrenceSentence
        if (recurrence != null) {
            repeatMark(tip = recurrence.replaceFirstChar { it.uppercase() })
            span(classes = "section-note series-note") { +"Reihe: $recurrence" }
        }
        p(classes = "public-event-partner") { +partnerMarkLine(view) }
    }
}
