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
