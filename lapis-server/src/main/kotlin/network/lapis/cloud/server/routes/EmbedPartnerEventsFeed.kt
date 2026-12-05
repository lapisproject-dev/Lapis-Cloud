package network.lapis.cloud.server.routes

import io.ktor.http.Parameters
import kotlinx.datetime.TimeZone
import kotlinx.serialization.Serializable
import network.lapis.cloud.server.partner.ForeignText
import network.lapis.cloud.server.partner.PartnerEventDisplay
import network.lapis.cloud.server.partner.PartnerEventView
import network.lapis.cloud.server.translation.TranslatableField
import network.lapis.cloud.server.translation.TranslationLanguages
import network.lapis.cloud.server.translation.TranslationOutcome
import network.lapis.cloud.shared.domain.CountryCodes

private const val MAX_ORIGIN_NAME_CHARS = 80
private const val HTTPS_PREFIX = "https://"

/**
 * V1.9.248 -- one FOREIGN event in `GET /api/embed/v1/events?quelle=alle`. Foreign, unreviewed text: a consumer renders it as text only.
 * `online` and `via` have no defaults on purpose: the encoder omits default values, and `false` / `[]` must always be on the wire.
 * There is deliberately no online link: the partner feed has none.
 */
@Serializable
internal data class EmbedPartnerEventItemDto(
    val title: String,
    /** UTC, `...Z`. */
    val startsAt: String,
    val endsAt: String,
    /** IANA zone of the origin, UTC when it does not validate. */
    val timezone: String,
    val locationText: String? = null,
    val online: Boolean,
    val summary: String? = null,
    val seriesText: String? = null,
    /** https, the origin's own host, re-validated. */
    val url: String,
    val originName: String,
    val originHost: String,
    val via: List<String>,
    /** V1.9.345 -- the language of `title`/`summary` of THIS entry (the origin's announced language, or the target when translated). Only when the language choice is active; omitted when unknown. */
    val lang: String? = null,
    /** V1.9.345 -- the language the origin announced; omitted when unknown. */
    val sourceLang: String? = null,
    /** V1.9.345 -- `true` iff `title`/`summary` are a stored machine translation. Only when the language choice is active. */
    val translated: Boolean? = null,
    val machineTranslated: Boolean? = null,
    /** V1.9.345 -- `true` iff a translation was wanted but is not ready yet (the entry is the original). */
    val translationPending: Boolean? = null,
    /** V1.9.357 -- the origin's own, unverified country code; omitted unless valid. */
    val country: String? = null,
)

@Serializable
internal data class EmbedEventListWithPartnersResponse(
    val events: List<EmbedEventListItemDto>,
    val partnerEvents: List<EmbedPartnerEventItemDto>,
)

/** Exactly one `quelle` parameter, exactly `alle`. Repeated, differently spelled or unknown values are the default feed. */
internal fun wantsPartnerEvents(params: Parameters): Boolean = params.getAll("quelle")?.let { it.size == 1 && it[0] == "alle" } == true

/** V1.9.278 -- exactly one `serien` parameter, exactly `eine`. Everything else (repeated, EINE, empty, alle, serien[]) is the default feed. */
internal fun wantsOneEntryPerSeries(params: Parameters): Boolean = params.getAll("serien")?.let { it.size == 1 && it[0] == "eine" } == true

/**
 * Pure. `null` = the event is dropped (its link does not pass the re-validation). [withLanguage] (V1.9.345) = the language choice is active: the
 * five language fields are added and, for a stored translation in [outcome], `title` and `summary` are replaced -- and ONLY those two; place,
 * series sentence, link, names and chain stay as received. Without it the entry is byte-identical to the one before the translation existed.
 */
internal fun PartnerEventView.toEmbedPartnerEventItem(
    outcome: TranslationOutcome? = null,
    withLanguage: Boolean = false,
): EmbedPartnerEventItemDto? {
    // The partner times are UTC already: format only (embedFeedUtc would convert a second time).
    val safeUrl = PartnerEventDisplay.revalidatedUrl(url = url, originHost = originHost) ?: return null
    if (!safeUrl.startsWith(HTTPS_PREFIX)) return null
    val translatedNow = withLanguage && outcome?.translated == true
    val shownTitle = if (translatedNow) outcome?.fields?.get(TranslatableField.TITLE) ?: title else title
    val shownSummary = if (translatedNow) summary?.let { outcome?.fields?.get(TranslatableField.SUMMARY) ?: it } else summary
    return EmbedPartnerEventItemDto(
        title = shownTitle,
        startsAt = embedFeedUtcFromSystem(startsAtUtc),
        endsAt = embedFeedUtcFromSystem(endsAtUtc),
        timezone = if (runCatching { TimeZone.of(timeZone) }.isSuccess) timeZone else "UTC",
        locationText = place?.takeIf { it.isNotBlank() },
        online = online,
        summary = shownSummary,
        seriesText = recurrenceSentence,
        url = safeUrl,
        originName = ForeignText.ellipsize(text = originName ?: originHost, maxChars = MAX_ORIGIN_NAME_CHARS),
        originHost = originHost,
        via = via,
        lang = if (withLanguage) (if (translatedNow) outcome?.deliveredLang else knownSourceLang()) else null,
        sourceLang = if (withLanguage) knownSourceLang() else null,
        translated = if (withLanguage) translatedNow else null,
        machineTranslated = if (withLanguage) translatedNow else null,
        translationPending = if (withLanguage) outcome?.translationPending == true else null,
        country = CountryCodes.strictCodeOrNull(countryCode),
    )
}

/** The origin's announced language when it is a supported code, else `null` (an unknown language is left out, never guessed). */
private fun PartnerEventView.knownSourceLang(): String? = sourceLang?.takeIf { it in TranslationLanguages.SUPPORTED }
