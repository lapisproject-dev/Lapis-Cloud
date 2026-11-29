package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import network.lapis.cloud.server.partner.PartnerEventView
import network.lapis.cloud.server.translation.TranslationOutcome

private val logger = KotlinLogging.logger {}

/**
 * One partner entry after the language choice. [outcome] `null` = untouched (no language choice, an old cache row without a key, or the
 * translation layer failed): the entry is the original.
 */
internal data class TranslatedPartnerView(
    val view: PartnerEventView,
    val outcome: TranslationOutcome?,
)

/**
 * V1.9.345 (T4) -- the "may this request start a model job" question of ONE HTTP request, asked at most once however many service calls (own events,
 * partner events) the request makes: the per-IP limiter is consulted ONE time and its answer is reused.
 */
internal class OnceSpend(
    private val ask: () -> Boolean,
) : () -> Boolean {
    private var answer: Boolean? = null

    @Synchronized
    override fun invoke(): Boolean = answer ?: ask().also { answer = it }
}

/**
 * The titles/summaries of the partner events of a public page or feed after the language choice. The SECOND caller of the partner translation
 * (together with nothing else: a tripwire pins `translatePartnerEvents` to this file). Must run OUTSIDE every database transaction, after the views
 * were loaded. Never throws for an operational reason: any failure gives the originals -- a broken translation layer must not break the page.
 *
 * [maxNewJobs] and [waitMs] are what is left of the request's budget after the own events were handled. Only entries with a translation key are
 * asked for (an entry cached before V179 has none and stays the original until the next fetch). Never logs a host, a text or a language code.
 */
internal suspend fun EmbedFeedTranslation.forPartnerEvents(
    views: List<PartnerEventView>,
    target: String?,
    spend: () -> Boolean,
    maxNewJobs: Int,
    waitMs: Long?,
): List<TranslatedPartnerView> {
    val untouched = views.map { TranslatedPartnerView(view = it, outcome = null) }
    if (target == null || views.isEmpty()) return untouched
    val keys = views.mapNotNull { it.translationKey }
    if (keys.isEmpty()) return untouched
    return try {
        val batch = service.translatePartnerEvents(keys = keys, target = target, maySpend = spend, maxNewJobs = maxNewJobs, waitMs = waitMs)
        views.map { TranslatedPartnerView(view = it, outcome = it.translationKey?.let(batch.outcomes::get)) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn { "partner events: translation layer failed, serving the originals (entries=${views.size}, ${e::class.simpleName})" }
        untouched
    }
}
