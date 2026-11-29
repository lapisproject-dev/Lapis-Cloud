package network.lapis.cloud.server.translation

import network.lapis.cloud.server.events.EventText
import java.text.Normalizer

/**
 * V1.9.347 (T6) -- the ONLY text of a carpool trip that is ever sent to the translation model: its `notes`. `fromPlace`, `toPlace`, date, time,
 * seats, the author's name, ids and the `meetingNote` are never read to build a prompt (a tripwire pins that this file and the service touch no
 * other text column).
 */
internal object CarpoolTranslationSource {
    /** Must equal `CarpoolValidation.MAX_NOTES_LENGTH` (a test pins that); a separate constant so the translation layer needs no import from `rpc`. */
    const val MAX_NOTES = 500

    private const val OPEN = LinkPlaceholders.OPEN
    private const val CLOSE = LinkPlaceholders.CLOSE

    /** The normalized notes (also what is hashed); a null, blank or empty text is not part of the map (nothing to translate). */
    fun fields(notes: String?): Map<TranslatableField, String> {
        val normalized = EventText.normalizeMultiline(notes ?: "")
        return if (normalized.isEmpty()) emptyMap() else mapOf(TranslatableField.NOTES to normalized)
    }

    fun hashes(fields: Map<TranslatableField, String>): Map<TranslatableField, String> = EventTranslationSource.hashes(fields)

    /**
     * The hostile-text guard on the RAW stored notes, before any normalization could hide something: no invisible or bidi control, no control
     * character other than line breaks and tab, no HTML-like markup, no Markdown link, no placeholder bracket, no non-ASCII digit, at most
     * [MAX_NOTES] code points. `false` means "never translated" (the original is shown), never "repaired".
     */
    fun acceptable(rawNotes: String?): Boolean {
        if (rawNotes.isNullOrEmpty()) return true
        val nfc = Normalizer.normalize(rawNotes, Normalizer.Form.NFC)
        if (nfc.codePointCount(0, nfc.length) > MAX_NOTES) return false
        if (nfc.codePoints().anyMatch { forbidden(it) }) return false
        if (EventText.containsHtmlLikeMarkup(nfc) || nfc.contains("](")) return false
        if (nfc.any { it == OPEN || it == CLOSE }) return false
        return AuctionCommerceCheck.sourceAcceptable(nfc)
    }

    private fun forbidden(cp: Int): Boolean =
        when {
            cp == '\n'.code || cp == '\r'.code || cp == '\t'.code || cp == ' '.code -> false
            cp < 0x20 || cp in 0x7F..0x9F -> true
            else -> PartnerTranslationGuard.isInvisibleControl(cp)
        }
}
