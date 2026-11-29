package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import kotlinx.coroutines.CancellationException
import network.lapis.cloud.server.partner.PartnerEventView
import network.lapis.cloud.server.translation.LanguageChoice
import network.lapis.cloud.server.translation.LanguageNegotiation
import network.lapis.cloud.server.translation.TranslatableField
import network.lapis.cloud.server.translation.TranslationLanguages
import network.lapis.cloud.server.translation.TranslationOutcome
import network.lapis.cloud.server.translation.TranslationService
import network.lapis.cloud.server.translation.TranslationState
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** Longest wait of the overview page for a translation job (the detail page waits the configured time). */
internal const val OVERVIEW_TRANSLATION_WAIT_MS = 1500L

/** What the HTML of a public page does with the event text (Welle V1.9.344, T3). */
internal enum class PublicContentMode {
    /** Nothing to mark: the page is rendered exactly as before the translation existed. */
    PLAIN,

    /** The delivered text is a stored machine translation. */
    TRANSLATED,

    /** The visitor asked for the original (`original=1`) although a translation could be delivered. */
    ORIGINAL_VIEW,

    /** A translation was asked for and is still being prepared: the original is shown with a status line. */
    PENDING,
}

internal data class PublicEventContent(
    val mode: PublicContentMode,
    val sourceLang: String,
    val deliveredLang: String,
    /** The language the visitor asked for (`?lang=`); only for [PublicContentMode.TRANSLATED], [PublicContentMode.ORIGINAL_VIEW] and [PublicContentMode.PENDING]. */
    val targetLang: String?,
    /** Only for [PublicContentMode.TRANSLATED]: the translated fields (a complete set). */
    val fields: Map<TranslatableField, String>,
) {
    companion object {
        val PLAIN =
            PublicEventContent(
                mode = PublicContentMode.PLAIN,
                sourceLang = TranslationLanguages.normalizeSource(null),
                deliveredLang = TranslationLanguages.normalizeSource(null),
                targetLang = null,
                fields = emptyMap(),
            )
    }
}

/**
 * Exactly ONE query value `original=1` asks for the original; every other shape (absent, `0`, `2`, repeated, empty) is ignored. Never echoes the
 * raw value.
 */
internal fun ApplicationCall.publicOriginalRequested(): Boolean =
    request.queryParameters
        .getAll("original")
        ?.singleOrNull() == "1"

/**
 * The content of the public detail page `/veranstaltung/{slug}` after the language choice. The ONE caller of the translation layer for this page
 * (a tripwire pins that, together with the embed feed route). Never throws for an operational reason: any failure gives [PublicContentMode.PLAIN]
 * (the original) -- a broken translation layer must not break the page. Never reads `Accept-Language`, never logs a language value or header.
 *
 * Rules: EMBED mode never translates (open point, documented); no/invalid/repeated `?lang=` is "no preference" = the original, without any model
 * call; `original=1` shows the original without any model call (and offers the way back only if a translation could be delivered).
 */
internal suspend fun EmbedFeedTranslation.forPublicEventPage(
    call: ApplicationCall,
    eventId: Uuid,
    isEmbed: Boolean,
): PublicEventContent {
    if (isEmbed) return PublicEventContent.PLAIN
    val choice = LanguageNegotiation.forPublicPage(call.request.queryParameters.getAll("lang"))
    val target = (choice as? LanguageChoice.Target)?.target ?: return PublicEventContent.PLAIN
    return try {
        if (call.publicOriginalRequested()) {
            if (service.translationOffered(eventId = eventId, target = target)) {
                PublicEventContent(
                    mode = PublicContentMode.ORIGINAL_VIEW,
                    sourceLang = service.contentLanguage(),
                    deliveredLang = service.contentLanguage(),
                    targetLang = target,
                    fields = emptyMap(),
                )
            } else {
                PublicEventContent.PLAIN
            }
        } else {
            val remoteKey = rateLimitKeyFor(remoteHost = call.request.origin.remoteHost)
            val batch =
                service.translateEvents(
                    eventIds = listOf(eventId),
                    target = target,
                    maySpend = { ipLimiter.checkAndRecord(remoteKey) },
                )
            val outcome = batch.outcomes[eventId]
            when {
                outcome == null -> PublicEventContent.PLAIN
                outcome.translated ->
                    PublicEventContent(
                        mode = PublicContentMode.TRANSLATED,
                        sourceLang = outcome.sourceLang,
                        deliveredLang = outcome.deliveredLang,
                        targetLang = target,
                        fields = outcome.fields,
                    )
                outcome.state == TranslationState.PENDING ->
                    PublicEventContent(
                        mode = PublicContentMode.PENDING,
                        sourceLang = outcome.sourceLang,
                        deliveredLang = outcome.sourceLang,
                        targetLang = target,
                        fields = emptyMap(),
                    )
                else -> PublicEventContent.PLAIN
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn { "public event page: translation layer failed, serving the original (${e::class.simpleName})" }
        PublicEventContent.PLAIN
    }
}

/** The overview page's view of the translation: translated titles per own event plus the flags of the page. */
internal data class PublicOverviewContent(
    val sourceLang: String,
    val target: String?,
    val translated: Map<Uuid, String>,
    val anyPending: Boolean,
    val originalView: Boolean,
    /** V1.9.345 (T4): the translated partner entries by their translation key (only translated outcomes). */
    val translatedPartners: Map<Uuid, TranslationOutcome> = emptyMap(),
) {
    /** `true` iff at least one entry (own or partner) shows a stored machine translation. */
    val anyTranslated: Boolean get() = translated.isNotEmpty() || translatedPartners.isNotEmpty()

    companion object {
        val NONE =
            PublicOverviewContent(
                sourceLang = TranslationLanguages.normalizeSource(null),
                target = null,
                translated = emptyMap(),
                anyPending = false,
                originalView = false,
            )
    }
}

/**
 * Titles of the events of `/veranstaltungen` after the language choice: the own events and (V1.9.345, T4) the partner entries. ONE request has ONE
 * spend question, ONE limit of new jobs and ONE wait budget capped at [OVERVIEW_TRANSLATION_WAIT_MS]: the own events first, the partner entries get
 * what is left. `original=1` skips the model entirely. Never throws for an operational reason.
 */
internal suspend fun EmbedFeedTranslation.forPublicOverview(
    call: ApplicationCall,
    eventIds: List<Uuid>,
    originalView: Boolean,
    partnerViews: List<PartnerEventView> = emptyList(),
): PublicOverviewContent {
    val choice = LanguageNegotiation.forPublicPage(call.request.queryParameters.getAll("lang"))
    val target = (choice as? LanguageChoice.Target)?.target ?: return PublicOverviewContent.NONE
    if (eventIds.isEmpty() && partnerViews.isEmpty()) return PublicOverviewContent.NONE
    if (originalView) return PublicOverviewContent.NONE.copy(originalView = true, target = target)
    return try {
        val remoteKey = rateLimitKeyFor(remoteHost = call.request.origin.remoteHost)
        val spend = OnceSpend { ipLimiter.checkAndRecord(remoteKey) }
        val start = TimeSource.Monotonic.markNow()
        val batch =
            if (eventIds.isEmpty()) {
                null
            } else {
                service.translateEvents(
                    eventIds = eventIds,
                    target = target,
                    maySpend = spend,
                    waitMs = OVERVIEW_TRANSLATION_WAIT_MS,
                )
            }
        val translated =
            batch
                ?.outcomes
                ?.filterValues { it.translated }
                ?.mapNotNull { (id, outcome) -> outcome.fields[TranslatableField.TITLE]?.let { id to it } }
                ?.toMap() ?: emptyMap()
        val partners =
            forPartnerEvents(
                views = partnerViews,
                target = target,
                spend = spend,
                maxNewJobs = (TranslationService.MAX_NEW_JOBS_PER_CALL - (batch?.newJobsStarted ?: 0)).coerceAtLeast(0),
                waitMs = maxOf(0L, OVERVIEW_TRANSLATION_WAIT_MS - start.elapsedNow().inWholeMilliseconds),
            )
        val translatedPartners =
            partners
                .mapNotNull { p -> p.view.translationKey?.let { key -> p.outcome?.takeIf { it.translated }?.let { key to it } } }
                .toMap()
        PublicOverviewContent(
            sourceLang = batch?.sourceLang ?: TranslationLanguages.normalizeSource(null),
            target = target,
            translated = translated,
            anyPending =
                (batch?.outcomes?.values?.any { it.translationPending } == true) || partners.any { it.outcome?.translationPending == true },
            originalView = false,
            translatedPartners = translatedPartners,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn { "public events overview: translation layer failed, serving the originals (${e::class.simpleName})" }
        PublicOverviewContent.NONE
    }
}
