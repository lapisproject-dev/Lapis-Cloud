package network.lapis.cloud.server.translation

import network.lapis.cloud.server.events.EventText

/** The translatable text of an own auction (title <= 200, description <= 4000) and the SHA-256 identity of each field. */
internal object AuctionTranslationSource {
    fun fields(
        title: String,
        description: String,
    ): Map<TranslatableField, String> {
        val result = LinkedHashMap<TranslatableField, String>()
        EventText.normalizeSingleLine(title).takeIf { it.isNotEmpty() }?.let { result[TranslatableField.TITLE] = it }
        EventText.normalizeMultiline(description).takeIf { it.isNotEmpty() }?.let { result[TranslatableField.DESCRIPTION] = it }
        return result
    }

    fun hashes(fields: Map<TranslatableField, String>): Map<TranslatableField, String> = EventTranslationSource.hashes(fields)

    /**
     * V1.9.348 (T5b): the hostile-text guard on the RAW stored title and description: no invisible or bidi control, no control character other than
     * line breaks and tab, no HTML-like markup, no Markdown link, no placeholder bracket, no non-ASCII digit. `false` = never translated.
     */
    fun acceptable(
        title: String,
        description: String,
    ): Boolean = acceptableText(title) && acceptableText(description)

    private fun acceptableText(raw: String): Boolean {
        if (raw.isEmpty()) return true
        val nfc = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC)
        if (nfc.codePoints().anyMatch { forbidden(it) }) return false
        if (EventText.containsHtmlLikeMarkup(nfc) || nfc.contains("](")) return false
        if (nfc.any { it == LinkPlaceholders.OPEN || it == LinkPlaceholders.CLOSE }) return false
        return AuctionCommerceCheck.sourceAcceptable(nfc)
    }

    private fun forbidden(cp: Int): Boolean =
        when {
            cp == '\n'.code || cp == '\r'.code || cp == '\t'.code || cp == ' '.code -> false
            cp < 0x20 || cp in 0x7F..0x9F -> true
            else -> PartnerTranslationGuard.isInvisibleControl(cp)
        }
}

/** The only translatable text of a partner auction hint: the title (<= 80 code points, never shortened). */
internal object PartnerAuctionTranslationSource {
    const val MAX_TITLE_CODE_POINTS = 80

    fun fields(title: String): Map<TranslatableField, String> {
        val normalized = EventText.normalizeSingleLine(title)
        return if (normalized.isEmpty()) emptyMap() else mapOf(TranslatableField.TITLE to normalized)
    }

    fun hashes(fields: Map<TranslatableField, String>): Map<TranslatableField, String> = EventTranslationSource.hashes(fields)
}
