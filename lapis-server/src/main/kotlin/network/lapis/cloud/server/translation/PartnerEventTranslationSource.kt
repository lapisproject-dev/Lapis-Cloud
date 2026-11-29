package network.lapis.cloud.server.translation

import network.lapis.cloud.server.events.EventText

/**
 * V1.9.345 (T4) -- the translatable text of a partner event: ONLY the title and the summary (the feed has nothing else that is free text and the
 * rest -- place, series sentence, link, names -- never goes to the model). Hash and prompt share the same normalized text, exactly like
 * [EventTranslationSource]; the hash is over the text AS RECEIVED, so a translation the partner might send is never taken over (there is no field
 * for it in the feed).
 */
internal object PartnerEventTranslationSource {
    fun fields(
        title: String,
        summary: String?,
    ): Map<TranslatableField, String> {
        val result = LinkedHashMap<TranslatableField, String>()
        EventText.normalizeSingleLine(title).takeIf { it.isNotEmpty() }?.let { result[TranslatableField.TITLE] = it }
        summary?.let(EventText::normalizeSingleLine)?.takeIf { it.isNotEmpty() }?.let { result[TranslatableField.SUMMARY] = it }
        return result
    }

    fun hashes(fields: Map<TranslatableField, String>): Map<TranslatableField, String> = EventTranslationSource.hashes(fields)

    fun hashes(
        title: String,
        summary: String?,
    ): Map<TranslatableField, String> = hashes(fields(title = title, summary = summary))
}
