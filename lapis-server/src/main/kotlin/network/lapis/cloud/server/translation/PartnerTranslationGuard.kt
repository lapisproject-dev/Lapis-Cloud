package network.lapis.cloud.server.translation

import network.lapis.cloud.server.events.EventText
import java.text.Normalizer

/**
 * V1.9.345 (T4) -- the hostile-text guard for the text of a FOREIGN server that is about to go (or has gone) to the translation model. Pure, no I/O.
 *
 * Two checks with the same character rules, at two different points of the pipeline:
 *  * [rawTextAcceptable] runs in the feed PARSER on the RAW text, BEFORE `ForeignText.clean` shortens and cleans it. After the cleaning it would be
 *    too late: the cleaning silently cuts a too long text and drops the bidi and control characters that a hostile text may rely on, so the
 *    stored copy would look innocent. A text that fails here is NEVER translated (and never repaired or cut: a shortened text is never translated).
 *  * [storedTextAcceptable] runs again right before the model call (second line: what is stored is a cache of foreign data, never trusted blindly).
 *
 * What is refused: bidi controls, zero-width characters, tag characters, variation selectors (all invisible, all usable to hide an instruction in
 * a text that looks harmless in the list), C0/C1 control characters, line breaks (title and summary are one line), a text longer than the field
 * limit in code points, and -- for the stored text -- HTML-like markup, a Markdown link and the placeholder brackets.
 */
internal object PartnerTranslationGuard {
    /** `null` or empty: nothing to translate, so nothing to refuse. */
    fun rawTextAcceptable(
        raw: String?,
        maxCodePoints: Int,
    ): Boolean {
        if (raw.isNullOrEmpty()) return true
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        if (nfc.codePointCount(0, nfc.length) > maxCodePoints) return false
        return nfc.codePoints().noneMatch { isForbidden(it) }
    }

    fun storedTextAcceptable(
        text: String?,
        maxCodePoints: Int,
    ): Boolean {
        if (text.isNullOrEmpty()) return true
        if (!rawTextAcceptable(raw = text, maxCodePoints = maxCodePoints)) return false
        if (EventText.containsHtmlLikeMarkup(text)) return false
        if (text.contains("](")) return false
        return text.none { it == LinkPlaceholders.OPEN || it == LinkPlaceholders.CLOSE }
    }

    /**
     * V1.9.346 (T5): the INVISIBLE characters only (bidi controls, zero width, tag characters, variation selectors, line/paragraph separator),
     * without the C0/C1 line breaks a multi-line text legitimately has. Shared with the commerce check of the translation validator.
     */
    fun isInvisibleControl(cp: Int): Boolean =
        when {
            cp == 0x061C || cp == 0x200E || cp == 0x200F -> true // Arabic letter mark, LRM, RLM
            cp in 0x202A..0x202E -> true // embeddings and overrides
            cp in 0x2066..0x2069 -> true // isolates
            cp in 0x200B..0x200D || cp == 0x2060 || cp == 0xFEFF -> true // zero width
            cp in 0xE0000..0xE007F -> true // tag characters
            cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF -> true // variation selectors: invisible, no use in a one-line title
            cp == 0x2028 || cp == 0x2029 -> true // line and paragraph separator
            else -> false
        }

    private fun isForbidden(cp: Int): Boolean =
        when {
            cp == ' '.code -> false
            cp < 0x20 || cp in 0x7F..0x9F -> true // C0, DEL, C1 (also CR/LF/TAB: one line only)
            else -> isInvisibleControl(cp)
        }
}
