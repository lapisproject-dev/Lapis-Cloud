package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.button
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.panel.vPanel

/**
 * V1.9.347 (T6) -- a text that arrived machine translated, with its marking line and the switch to the original. The text of both versions is
 * third-party data, so it goes through [untrustedDiv] / [sanitizeUntrustedI18nText] like every other member text; nothing is ever assigned as
 * HTML. The `lang` attribute follows the shown language. The swap happens on the same spot (only `content` and `lang` change), without a server
 * call and without storing anything. No icon: the words carry the meaning.
 *
 * Without a translation ([translated] null) the plain original is drawn and NO marking line appears.
 */
internal fun Container.machineTranslatedText(
    original: String,
    translated: String?,
    sourceLang: String?,
    targetLang: String?,
    textClasses: String = "small",
    marking: MachineTranslationMarking = MachineTranslationMarking.Default,
) {
    val initial =
        MachineTranslatedTextUi.initial(
            original = original,
            translated = translated,
            sourceLang = sourceLang,
            targetLang = targetLang,
        )
    if (initial == null || translated == null) {
        untrustedDiv(original) { addCssClasses(textClasses) }
        return
    }
    val first: MachineTranslatedTextUi.View = initial
    val box = vPanel(spacing = 2)
    val text: Div = box.untrustedDiv(first.text) { addCssClasses(textClasses) }
    first.lang?.let { text.setAttribute("lang", it) }
    val markingLine = box.div("") { addCssClasses(MachineTranslatedTextUi.markingClasses(marking)) }
    markingLine.span(MachineTranslatedTextUi.markingText(marking))
    markingLine.span(" · ")
    val switch: Button = markingLine.button(first.linkLabel, style = ButtonStyle.LINK, className = "p-0 align-baseline small")
    switch.setAttribute("type", "button")
    switch.setAttribute("aria-pressed", first.pressed.toString())
    var view: MachineTranslatedTextUi.View = first
    switch.onClick {
        view =
            MachineTranslatedTextUi.toggle(
                current = view,
                original = original,
                translated = translated,
                sourceLang = sourceLang,
                targetLang = targetLang,
            )
        text.content = sanitizeUntrustedI18nText(view.text)
        val lang = view.lang
        if (lang != null) text.setAttribute("lang", lang) else text.removeAttribute("lang")
        switch.text = view.linkLabel
        switch.setAttribute("aria-pressed", view.pressed.toString())
    }
}
