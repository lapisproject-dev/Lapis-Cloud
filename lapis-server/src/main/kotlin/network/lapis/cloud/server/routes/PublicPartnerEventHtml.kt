package network.lapis.cloud.server.routes

import kotlinx.html.P
import kotlinx.html.UL
import kotlinx.html.a
import kotlinx.html.img
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.unsafe
import network.lapis.cloud.server.geo.CountryDisplayNames
import network.lapis.cloud.server.geo.flagAssetPath
import network.lapis.cloud.server.partner.ForeignText
import network.lapis.cloud.server.partner.PartnerEventView
import network.lapis.cloud.server.translation.TranslatableField
import network.lapis.cloud.server.translation.TranslationLanguages
import network.lapis.cloud.server.translation.TranslationOutcome
import network.lapis.cloud.shared.domain.PartnerServerKind
import java.util.Locale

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

/** The two halves of the mark line; the country (with its flag on the pages) goes between them. */
private fun markHead(view: PartnerEventView): String {
    val prefix = if (view.kind == PartnerServerKind.PARTNER) "Partnerserver" else "Fremdserver"
    if (view.hops <= 1) return "$prefix: ${ForeignText.ellipsize(text = view.rootName, maxChars = NAME_MAX_CHARS)}"
    val origin = ForeignText.ellipsize(text = view.originName ?: view.originHost, maxChars = NAME_MAX_CHARS)
    val withHost = if (view.originName != null) "$origin (${view.originHost})" else origin
    return "$prefix: $withHost"
}

private fun markTail(view: PartnerEventView): String =
    if (view.hops <= 1) "" else " · über ${ForeignText.ellipsize(text = view.rootName, maxChars = NAME_MAX_CHARS)}"

/**
 * "Partnerserver: Name[ · Land]" (direct partner) or "Partnerserver|Fremdserver: Name (host)[ · Land] · über Partner" (reached through one).
 * The prefix follows [PartnerEventView.kind]: an origin that is a direct partner is never called foreign. Names are cut to 60 characters.
 * [countryName] comes from the JDK, never from foreign text.
 */
internal fun partnerMarkLine(
    view: PartnerEventView,
    countryName: String? = null,
): String = markHead(view) + (countryName?.let { " · $it" } ?: "") + markTail(view)

/** The mark line of a public page: as [partnerMarkLine], with the flag directly in front of the country name. */
private fun P.partnerMark(
    view: PartnerEventView,
    lang: PublicLanguage?,
) {
    val flag = flagAssetPath(view.countryCode)
    val code = view.countryCode
    if (flag == null || code == null) {
        +partnerMarkLine(view = view)
        return
    }
    val pageLang = lang?.code ?: "de"
    +"${markHead(view)} · "
    img(alt = "", src = flag, classes = "country-flag") {
        attributes["aria-hidden"] = "true"
        attributes["width"] = "16"
        attributes["height"] = "12"
        attributes["loading"] = "lazy"
        attributes["decoding"] = "async"
    }
    span {
        attributes["lang"] = pageLang
        +CountryDisplayNames.name(code = code, locale = Locale.forLanguageTag(pageLang))
    }
    +markTail(view)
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
        p(classes = "public-event-partner") { partnerMark(view = view, lang = lang) }
    }
}
