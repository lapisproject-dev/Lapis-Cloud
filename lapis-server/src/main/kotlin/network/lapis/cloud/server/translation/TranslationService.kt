package network.lapis.cloud.server.translation

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.ai.llm.LlmClient
import network.lapis.cloud.server.ai.llm.LlmRequest
import network.lapis.cloud.server.ai.llm.LlmResult
import network.lapis.cloud.server.auction.federation.AuctionReceivedStore
import network.lapis.cloud.server.carpool.CarpoolParticipations
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.AuctionTable
import network.lapis.cloud.server.db.generated.CarpoolPostingTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.events.series.EventSeriesLineage
import network.lapis.cloud.server.partner.PartnerEventDisplay
import network.lapis.cloud.server.partner.PartnerServerStore
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.shared.domain.AuctionFederationLimits
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

/** The answer of [TranslationService.translateEvents]: one outcome per requested (distinct, known or unknown) event id, plus the content language. */
internal data class TranslationBatch(
    val sourceLang: String,
    val outcomes: Map<Uuid, TranslationOutcome>,
    /** V1.9.345: how many NEW model jobs this call started (so a caller that also translates partner events keeps ONE limit per request). */
    val newJobsStarted: Int = 0,
)

/** V1.9.345 (T4): the answer of [TranslationService.translatePartnerEvents], one outcome per requested (distinct) translation key. */
internal data class PartnerTranslationBatch(
    val outcomes: Map<Uuid, TranslationOutcome>,
    val newJobsStarted: Int,
)

/**
 * Just-in-time translation of the public text of an event (Welle V1.9.342 T1: the core; V1.9.343 T2: the embed events feed is the one caller of [translateEvents]; no UI, off by default).
 *
 * Contract of [translateEvent]: it NEVER throws for an operational reason and ALWAYS answers with a complete set of fields -- the translation
 * or the original, never a mixture. A request waits at most [TranslateConfig.waitTimeoutMs]; a slower job keeps running in the service's own
 * scope and the NEXT request finds its result (the answer of the slow request is the original with `translationPending`).
 *
 * Guarantees, in the order a reviewer should check them:
 *  1. **Nothing leaves the server unless** the feature is operational, the organisation switched it on (V1.9.344), the event is public (see [EventTranslationEligibility]) and the author
 *     consented (`event.translation_consent`). Only the four text fields are sent, never place, price, date or link.
 *  2. **Single flight**: any number of concurrent requests for the same (content, language pair, source hashes) share ONE model call.
 *  3. **Re-check at write time**: the job stores its result only if, under the event row lock, the event is still public, the consent is still
 *     given with the SAME decision timestamp (the "generation"), the text hashes are unchanged and the source language is unchanged. A revoke
 *     (also revoke + re-grant) therefore always wins over a running job. [cancelInFlight] is only a best-effort shortcut.
 *  4. **Cost bounds**: a daily character budget, a per-content size cap, a semaphore around the model call, a bounded number of distinct
 *     in-flight jobs, and a cooldown after a failure. There is NO automatic retry: only a later request starts the next attempt.
 *  5. **No model output is trusted**: [TranslationValidator] discards (never repairs) a doubtful answer.
 *
 * Provider HTTP never runs inside a database transaction (V1.9.55 rule).
 */
internal class TranslationService(
    private val config: TranslateConfig,
    private val llm: LlmClient?,
    private val budget: TranslationDailyBudget = TranslationDailyBudget(dailyChars = config.dailyCharBudget),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val now: () -> Instant = { Clock.System.now() },
    /** V1.9.345 (T4): the extra bounds of the translation of partner content (per origin, per root partner, share of the daily budget). */
    val partnerBudget: TranslationPartnerBudget = TranslationPartnerBudget(dailyChars = config.dailyCharBudget, now = now),
) : AutoCloseable {
    private data class FlightKey(
        val type: TranslatableContentType,
        val id: Uuid,
        val sourceLang: String,
        val targetLang: String,
        val hashes: Map<TranslatableField, String>,
    )

    private sealed interface JobResult {
        data class Translated(
            val fields: Map<TranslatableField, String>,
        ) : JobResult

        data class Failed(
            val reason: String,
        ) : JobResult

        data object Stale : JobResult
    }

    private class Snapshot(
        val isPublic: Boolean,
        val consent: Boolean,
        val consentAt: LocalDateTime?,
        val sourceLang: String,
        val fields: Map<TranslatableField, String>,
        val hashes: Map<TranslatableField, String>,
        /** V1.9.344: the organisation's instance switch (`organization_settings.translation_enabled`). */
        val orgEnabled: Boolean,
        /** V1.9.345 (T4): only for a partner event. */
        val partner: PartnerFacts? = null,
        /** V1.9.347 (T6): only for a carpool trip. */
        val carpool: CarpoolFacts? = null,
        /** V1.9.348 (T5b): only for an auction. */
        val auction: AuctionFacts? = null,
        /** V1.9.351 (T5c): only for a partner auction hint -- how many servers it passed (1 = the origin itself). */
        val hintHops: Int = 0,
    )

    /** What the auction rules need besides the text: who sells (never shown, only compared with the viewer) and the hostile-text verdict. */
    private class AuctionFacts(
        val sellerId: Uuid,
        val textAcceptable: Boolean,
    )

    /** What the carpool rules need besides the text: who wrote the note (never shown, only compared with the viewer) and the hostile-text verdict. */
    private class CarpoolFacts(
        val authorId: Uuid,
        val textAcceptable: Boolean,
    )

    /** What the partner-event rules need besides the text; every field is decided by [PartnerEventDisplay.loadTranslationFacts] and the guard. */
    private class PartnerFacts(
        val rootPartnerId: Uuid,
        val originHost: String,
        val rootAllowed: Boolean,
        val chainAllowed: Boolean,
        val textAcceptable: Boolean,
    )

    private val inFlight = HashMap<FlightKey, Deferred<JobResult>>()
    private val flightLock = Any()
    private val cooldownUntil = ConcurrentHashMap<FlightKey, Instant>()
    private val callPermits = Semaphore(config.maxConcurrentCalls)
    private val modelProfile: String =
        "${config.provider?.auditName ?: "none"}:${config.model ?: "none"}".take(MODEL_PROFILE_MAX)

    private val operational: Boolean get() = llm != null && config.isOperational

    /** The longest a request waits for model jobs (the ceiling of every `waitMs`). */
    val waitBudgetMs: Long get() = config.waitTimeoutMs

    /** `true` iff a translation could be started at all (feature on, provider complete). */
    val isOperational: Boolean get() = operational

    /** V1.9.344: `true` iff the operator configured the service AND the organisation switched it on (one short read). */
    suspend fun isAvailable(): Boolean = operational && withContext(Dispatchers.IO) { transaction { OrganizationTranslationSwitch.load() } }

    /**
     * V1.9.344: could a translation of this event into [target] be delivered right now (public, consent, switch, operational, not the source
     * language)? One read, NO cache access and NO job -- for the "show translation" link of the original view only.
     */
    suspend fun translationOffered(
        eventId: Uuid,
        target: String,
    ): Boolean {
        if (!operational || target !in TranslationLanguages.SUPPORTED) return false
        val snapshot = withContext(Dispatchers.IO) { transaction { loadSnapshot(eventId) } }
        return decide(snapshot = snapshot, requested = target) == null
    }

    suspend fun translateEvent(
        eventId: Uuid,
        preferences: List<String>,
    ): TranslationOutcome {
        val requested = TranslationLanguages.resolveTarget(preferences)
        val snapshot = withContext(Dispatchers.IO) { transaction { loadSnapshot(eventId) } }

        fun original(state: TranslationState) = originalOutcome(snapshot = snapshot, requested = requested, state = state)
        decide(snapshot = snapshot, requested = requested)?.let { return original(it) }
        snapshot ?: return original(TranslationState.NOT_FOUND)
        val cached =
            withContext(Dispatchers.IO) {
                transaction {
                    ContentTranslationStore.findAll(
                        type = TranslatableContentType.EVENT,
                        id = eventId,
                        sourceLang = snapshot.sourceLang,
                        targetLang = requested,
                        hashes = snapshot.hashes,
                    )
                }
            }
        val translatedOutcome = { translations: Map<TranslatableField, String> ->
            TranslationOutcome(
                deliveredLang = requested,
                sourceLang = snapshot.sourceLang,
                requestedLang = requested,
                state = TranslationState.TRANSLATED,
                fields = snapshot.fields + translations,
            )
        }
        val missing = snapshot.hashes.filterKeys { it !in cached }
        if (missing.isEmpty()) return translatedOutcome(cached)
        // V1.9.356: another occurrence of the same series line may already hold the same texts -- copy instead of a new job.
        val sibling = seriesSiblingHit(eventId = eventId, target = requested, snapshot = snapshot, missing = missing)
        sibling.fields?.let { return translatedOutcome(cached + it) }

        val key =
            FlightKey(
                type = TranslatableContentType.EVENT,
                id = eventId,
                sourceLang = snapshot.sourceLang,
                targetLang = requested,
                hashes = missing,
            )
        cooldownUntil[key]?.let { until ->
            if (now() <
                until
            ) {
                return original(TranslationState.PENDING)
            } else {
                cooldownUntil.remove(key, until)
            }
        }
        val job = startOrJoin(key = key, snapshot = snapshot, allowCreate = true) ?: return original(TranslationState.PENDING)
        val awaited = awaitJob(job = job, timeoutMs = config.waitTimeoutMs)
        return when (val result = awaited) {
            is JobResult.Translated -> translatedOutcome(cached + result.fields)
            else -> original(TranslationState.PENDING)
        }
    }

    /** The language the public content is written in (one settings read). */
    suspend fun contentLanguage(): String = withContext(Dispatchers.IO) { transaction { loadSourceLang() } }

    /**
     * The batch form for feeds (T2). [target] must be one of [TranslationLanguages.SUPPORTED]. One read for all snapshots and the content
     * language, ONE store query for all cache hits. [maySpend] is asked at most ONCE per call, and only right before the first NEW job would
     * be started (never for a cache hit, a joined job or a cooling-down entry); `false` leaves the affected entries pending without a job. At
     * most [maxNewJobs] new jobs start per call, the rest stays pending. All jobs of the call share ONE wait budget of
     * [TranslateConfig.waitTimeoutMs]. Not operational: only the content language is read, every entry is [TranslationState.DISABLED].
     * Same decision rules as [translateEvent] (one private [decide]); the model call stays at its one place under the semaphore.
     * [waitMs] (V1.9.344) can only SHORTEN the wait budget ([TranslateConfig.waitTimeoutMs] is the ceiling; never negative).
     * The organisation switch off: every entry is [TranslationState.DISABLED] at once, no cache access.
     */
    suspend fun translateEvents(
        eventIds: List<Uuid>,
        target: String,
        maySpend: () -> Boolean,
        maxNewJobs: Int = MAX_NEW_JOBS_PER_CALL,
        waitMs: Long? = null,
    ): TranslationBatch {
        require(target in TranslationLanguages.SUPPORTED) { "unsupported target language" }
        val ids = eventIds.distinct()
        if (!operational) {
            val source = contentLanguage()
            return TranslationBatch(
                sourceLang = source,
                outcomes =
                    ids.associateWith {
                        TranslationOutcome(
                            deliveredLang = source,
                            sourceLang = source,
                            requestedLang = target,
                            state = TranslationState.DISABLED,
                            fields = emptyMap(),
                        )
                    },
            )
        }
        val (sourceLang, snapshots) = withContext(Dispatchers.IO) { transaction { loadSnapshots(ids) } }
        val outcomes = LinkedHashMap<Uuid, TranslationOutcome>()
        val candidates = LinkedHashMap<Uuid, Snapshot>()
        for (id in ids) {
            val snapshot = snapshots[id]
            val state = decide(snapshot = snapshot, requested = target)
            if (state != null) {
                outcomes[id] = originalOutcome(snapshot = snapshot, requested = target, state = state, sourceFallback = sourceLang)
            } else {
                candidates[id] = checkNotNull(snapshot)
            }
        }
        val cached =
            if (candidates.isEmpty()) {
                emptyMap()
            } else {
                withContext(Dispatchers.IO) {
                    transaction {
                        ContentTranslationStore.findAllForMany(
                            type = TranslatableContentType.EVENT,
                            hashesById = candidates.mapValues { it.value.hashes },
                            sourceLang = sourceLang,
                            targetLang = target,
                        )
                    }
                }
            }

        fun translated(
            snapshot: Snapshot,
            translations: Map<TranslatableField, String>,
        ) = TranslationOutcome(
            deliveredLang = target,
            sourceLang = sourceLang,
            requestedLang = target,
            state = TranslationState.TRANSLATED,
            fields = snapshot.fields + translations,
        )

        val jobs = LinkedHashMap<Uuid, Deferred<JobResult>>()
        var started = 0
        var spendAnswer: Boolean? = null
        // V1.9.356: one new job per series line and text per call; the other occurrences stay pending and copy its result next time.
        val seriesGroups = HashSet<Pair<Uuid, Map<TranslatableField, String>>>()
        for ((id, snapshot) in candidates) {
            val have = cached[id] ?: emptyMap()
            val missing = snapshot.hashes.filterKeys { it !in have }
            if (missing.isEmpty()) {
                outcomes[id] = translated(snapshot, have)
                continue
            }
            val sibling = seriesSiblingHit(eventId = id, target = target, snapshot = snapshot, missing = missing)
            val copied = sibling.fields
            if (copied != null) {
                outcomes[id] = translated(snapshot, have + copied)
                continue
            }
            val key =
                FlightKey(
                    type = TranslatableContentType.EVENT,
                    id = id,
                    sourceLang = sourceLang,
                    targetLang = target,
                    hashes = missing,
                )
            val pending = originalOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING)
            val cooldown = cooldownUntil[key]
            if (cooldown != null) {
                if (now() < cooldown) {
                    outcomes[id] = pending
                    continue
                }
                cooldownUntil.remove(key, cooldown)
            }
            // Joining a running job costs nothing; only a NEW job asks the spend question (outside the flight lock).
            val running = startOrJoin(key = key, snapshot = snapshot, allowCreate = false)
            if (running != null) {
                jobs[id] = running
                continue
            }
            val group = sibling.lineRoot?.let { it to missing }
            if (started >= maxNewJobs || (group != null && group in seriesGroups)) {
                outcomes[id] = pending
                continue
            }
            val allowed = spendAnswer ?: maySpend().also { spendAnswer = it }
            val job = if (allowed) startOrJoin(key = key, snapshot = snapshot, allowCreate = true) else null
            if (job == null) {
                outcomes[id] = pending
                continue
            }
            started++
            group?.let { seriesGroups += it }
            jobs[id] = job
        }
        // ONE wait budget for the whole call, not one per entry.
        val deadline = TimeSource.Monotonic.markNow() + maxOf(0L, minOf(waitMs ?: config.waitTimeoutMs, config.waitTimeoutMs)).milliseconds
        for ((id, job) in jobs) {
            val snapshot = candidates.getValue(id)
            val remainingMs = (-deadline.elapsedNow()).inWholeMilliseconds
            val result = awaitJob(job = job, timeoutMs = remainingMs)
            outcomes[id] =
                if (result is JobResult.Translated) {
                    translated(snapshot, (cached[id] ?: emptyMap()) + result.fields)
                } else {
                    originalOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING)
                }
        }
        return TranslationBatch(sourceLang = sourceLang, outcomes = ids.associateWith { outcomes.getValue(it) }, newJobsStarted = started)
    }

    /**
     * V1.9.347 (T6): the batch form for the `notes` of CARPOOL trips, for the MEMBERS' carpool list only (one caller, outside every transaction).
     * [postingIds] are the trips about to be shown (distinct, at most [MAX_CARPOOL_IDS]). Same contract as [translateEvents] (never throws for an
     * operational reason, [maySpend] asked at most once and only before the first NEW job, [maxNewJobs] and one wait budget), with the gates of
     * [decideCarpool], whose order is pinned by a test. The viewer is only compared with the author: nobody translates their own note.
     * Not operational, or the main switch or the carpool switch off: every entry is [TranslationState.DISABLED] and no cache is read.
     */
    suspend fun translateCarpoolPostings(
        postingIds: List<Uuid>,
        viewerMemberId: Uuid,
        target: String,
        maySpend: () -> Boolean,
        maxNewJobs: Int = MAX_NEW_JOBS_PER_CALL,
        waitMs: Long? = null,
    ): TranslationBatch {
        require(target in TranslationLanguages.SUPPORTED) { "unsupported target language" }
        val ids = postingIds.distinct().take(MAX_CARPOOL_IDS)

        fun disabled(source: String) =
            TranslationBatch(
                sourceLang = source,
                outcomes =
                    ids.associateWith {
                        carpoolOutcome(
                            snapshot = null,
                            requested = target,
                            state = TranslationState.DISABLED,
                            source = source,
                        )
                    },
            )
        if (!operational || ids.isEmpty()) return disabled(TranslationLanguages.normalizeSource(null))
        val (settings, snapshots) = withContext(Dispatchers.IO) { transaction { loadCarpoolSnapshots(ids) } }
        val sourceLang = TranslationLanguages.normalizeSource(settings.contentLanguage)
        if (!settings.effective) return disabled(sourceLang)
        val outcomes = LinkedHashMap<Uuid, TranslationOutcome>()
        val candidates = LinkedHashMap<Uuid, Snapshot>()
        for (id in ids) {
            val snapshot = snapshots[id]
            val state = decideCarpool(snapshot = snapshot, requested = target, viewerMemberId = viewerMemberId)
            if (state != null) {
                outcomes[id] = carpoolOutcome(snapshot = snapshot, requested = target, state = state, source = sourceLang)
            } else {
                candidates[id] = checkNotNull(snapshot)
            }
        }
        val cached =
            if (candidates.isEmpty()) {
                emptyMap()
            } else {
                withContext(Dispatchers.IO) {
                    transaction {
                        ContentTranslationStore.findAllForMany(
                            type = TranslatableContentType.CARPOOL,
                            hashesById = candidates.mapValues { it.value.hashes },
                            sourceLang = sourceLang,
                            targetLang = target,
                        )
                    }
                }
            }

        fun translated(
            snapshot: Snapshot,
            translations: Map<TranslatableField, String>,
        ) = TranslationOutcome(
            deliveredLang = target,
            sourceLang = sourceLang,
            requestedLang = target,
            state = TranslationState.TRANSLATED,
            fields = snapshot.fields + translations,
        )

        val jobs = LinkedHashMap<Uuid, Deferred<JobResult>>()
        var started = 0
        var spendAnswer: Boolean? = null
        for ((id, snapshot) in candidates) {
            val have = cached[id] ?: emptyMap()
            val missing = snapshot.hashes.filterKeys { it !in have }
            if (missing.isEmpty()) {
                outcomes[id] = translated(snapshot, have)
                continue
            }
            val key =
                FlightKey(
                    type = TranslatableContentType.CARPOOL,
                    id = id,
                    sourceLang = sourceLang,
                    targetLang = target,
                    hashes = missing,
                )
            val pending = carpoolOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING, source = sourceLang)
            val cooldown = cooldownUntil[key]
            if (cooldown != null) {
                if (now() < cooldown) {
                    outcomes[id] = pending
                    continue
                }
                cooldownUntil.remove(key, cooldown)
            }
            val running = startOrJoin(key = key, snapshot = snapshot, allowCreate = false)
            if (running != null) {
                jobs[id] = running
                continue
            }
            if (started >= maxNewJobs) {
                outcomes[id] = pending
                continue
            }
            val allowed = spendAnswer ?: maySpend().also { spendAnswer = it }
            val job = if (allowed) startOrJoin(key = key, snapshot = snapshot, allowCreate = true) else null
            if (job == null) {
                outcomes[id] = pending
                continue
            }
            started++
            jobs[id] = job
        }
        val deadline = TimeSource.Monotonic.markNow() + maxOf(0L, minOf(waitMs ?: config.waitTimeoutMs, config.waitTimeoutMs)).milliseconds
        for ((id, job) in jobs) {
            val snapshot = candidates.getValue(id)
            val remainingMs = (-deadline.elapsedNow()).inWholeMilliseconds
            val result = awaitJob(job = job, timeoutMs = remainingMs)
            outcomes[id] =
                if (result is JobResult.Translated) {
                    translated(snapshot, (cached[id] ?: emptyMap()) + result.fields)
                } else {
                    carpoolOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING, source = sourceLang)
                }
        }
        return TranslationBatch(sourceLang = sourceLang, outcomes = ids.associateWith { outcomes.getValue(it) }, newJobsStarted = started)
    }

    /**
     * V1.9.348 (T5b): the batch form for title and description of AUCTIONS, for the MEMBERS' auction list and detail only (one caller, outside every transaction).
     * [auctionIds] are the auctions about to be shown (distinct, at most [MAX_AUCTION_IDS]). Same contract as [translateEvents] (never throws for an
     * operational reason, [maySpend] asked at most once and only before the first NEW job, [maxNewJobs] and one wait budget), with the gates of
     * [decideAuction], whose order is pinned by a test. The viewer is only compared with the seller: nobody translates their own auction.
     * Not operational, or the main switch or the auction switch off: every entry is [TranslationState.DISABLED] and no cache is read.
     */
    suspend fun translateAuctions(
        auctionIds: List<Uuid>,
        viewerMemberId: Uuid,
        target: String,
        maySpend: () -> Boolean,
        maxNewJobs: Int = MAX_NEW_JOBS_PER_CALL,
        waitMs: Long? = null,
    ): TranslationBatch {
        require(target in TranslationLanguages.SUPPORTED) { "unsupported target language" }
        val ids = auctionIds.distinct().take(MAX_AUCTION_IDS)

        fun disabled(source: String) =
            TranslationBatch(
                sourceLang = source,
                outcomes =
                    ids.associateWith {
                        auctionOutcome(
                            snapshot = null,
                            requested = target,
                            state = TranslationState.DISABLED,
                            source = source,
                        )
                    },
            )
        if (!operational || ids.isEmpty()) return disabled(TranslationLanguages.normalizeSource(null))
        val (settings, snapshots) = withContext(Dispatchers.IO) { transaction { loadAuctionSnapshots(ids) } }
        val sourceLang = TranslationLanguages.normalizeSource(settings.contentLanguage)
        if (!settings.effective) return disabled(sourceLang)
        val outcomes = LinkedHashMap<Uuid, TranslationOutcome>()
        val candidates = LinkedHashMap<Uuid, Snapshot>()
        for (id in ids) {
            val snapshot = snapshots[id]
            val state = decideAuction(snapshot = snapshot, requested = target, viewerMemberId = viewerMemberId)
            if (state != null) {
                outcomes[id] = auctionOutcome(snapshot = snapshot, requested = target, state = state, source = sourceLang)
            } else {
                candidates[id] = checkNotNull(snapshot)
            }
        }
        val cached =
            if (candidates.isEmpty()) {
                emptyMap()
            } else {
                withContext(Dispatchers.IO) {
                    transaction {
                        ContentTranslationStore.findAllForMany(
                            type = TranslatableContentType.AUCTION,
                            hashesById = candidates.mapValues { it.value.hashes },
                            sourceLang = sourceLang,
                            targetLang = target,
                        )
                    }
                }
            }

        fun translated(
            snapshot: Snapshot,
            translations: Map<TranslatableField, String>,
        ) = TranslationOutcome(
            deliveredLang = target,
            sourceLang = sourceLang,
            requestedLang = target,
            state = TranslationState.TRANSLATED,
            fields = snapshot.fields + translations,
        )

        val jobs = LinkedHashMap<Uuid, Deferred<JobResult>>()
        var started = 0
        var spendAnswer: Boolean? = null
        for ((id, snapshot) in candidates) {
            val have = cached[id] ?: emptyMap()
            val missing = snapshot.hashes.filterKeys { it !in have }
            if (missing.isEmpty()) {
                outcomes[id] = translated(snapshot, have)
                continue
            }
            val key =
                FlightKey(
                    type = TranslatableContentType.AUCTION,
                    id = id,
                    sourceLang = sourceLang,
                    targetLang = target,
                    hashes = missing,
                )
            val pending = auctionOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING, source = sourceLang)
            val cooldown = cooldownUntil[key]
            if (cooldown != null) {
                if (now() < cooldown) {
                    outcomes[id] = pending
                    continue
                }
                cooldownUntil.remove(key, cooldown)
            }
            val running = startOrJoin(key = key, snapshot = snapshot, allowCreate = false)
            if (running != null) {
                jobs[id] = running
                continue
            }
            if (started >= maxNewJobs) {
                outcomes[id] = pending
                continue
            }
            val allowed = spendAnswer ?: maySpend().also { spendAnswer = it }
            val job = if (allowed) startOrJoin(key = key, snapshot = snapshot, allowCreate = true) else null
            if (job == null) {
                outcomes[id] = pending
                continue
            }
            started++
            jobs[id] = job
        }
        val deadline = TimeSource.Monotonic.markNow() + maxOf(0L, minOf(waitMs ?: config.waitTimeoutMs, config.waitTimeoutMs)).milliseconds
        for ((id, job) in jobs) {
            val snapshot = candidates.getValue(id)
            val remainingMs = (-deadline.elapsedNow()).inWholeMilliseconds
            val result = awaitJob(job = job, timeoutMs = remainingMs)
            outcomes[id] =
                if (result is JobResult.Translated) {
                    translated(snapshot, (cached[id] ?: emptyMap()) + result.fields)
                } else {
                    auctionOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING, source = sourceLang)
                }
        }
        return TranslationBatch(sourceLang = sourceLang, outcomes = ids.associateWith { outcomes.getValue(it) }, newJobsStarted = started)
    }

    /**
     * V1.9.345 (T4): the batch form for PARTNER events. [keys] are `translation_key` values ([PartnerTranslationKey]) of rows the caller is about to
     * show (distinct, at most [network.lapis.cloud.server.partner.PartnerEventDisplay.MAX_PARTNER_ITEMS]). Same contract as [translateEvents]
     * (never throws for an operational reason, [maySpend] asked at most once and only before the first NEW job, one wait budget), with the gates of
     * [decidePartner] and these differences:
     *  * the source language is the one the ORIGIN announced, per event; there is no content language of this server involved;
     *  * ONE job = ONE partner event: the text of two events (or of two partners) never shares a prompt;
     *  * [maxNewJobs] and [waitMs] are what is LEFT of the request's budget after the own events were handled, so one HTTP request has one limit;
     *  * a job additionally needs the [partnerBudget] (per origin, per root partner, share of the daily budget).
     * Not operational or the organisation switch off: every entry is [TranslationState.DISABLED] and NOTHING is read from the partner tables.
     */
    suspend fun translatePartnerEvents(
        keys: List<Uuid>,
        target: String,
        maySpend: () -> Boolean,
        maxNewJobs: Int = MAX_NEW_JOBS_PER_CALL,
        waitMs: Long? = null,
    ): PartnerTranslationBatch {
        require(target in TranslationLanguages.SUPPORTED) { "unsupported target language" }
        val ids = keys.distinct().take(MAX_PARTNER_KEYS)

        fun disabled() =
            PartnerTranslationBatch(
                outcomes = ids.associateWith { partnerOutcome(snapshot = null, requested = target, state = TranslationState.DISABLED) },
                newJobsStarted = 0,
            )
        if (!operational || ids.isEmpty()) return disabled()
        val (orgEnabled, snapshots) = withContext(Dispatchers.IO) { transaction { loadPartnerSnapshots(ids) } }
        if (!orgEnabled) return disabled()
        val outcomes = LinkedHashMap<Uuid, TranslationOutcome>()
        val candidates = LinkedHashMap<Uuid, Snapshot>()
        for (id in ids) {
            val snapshot = snapshots[id]
            val state = decidePartner(snapshot = snapshot, requested = target)
            if (state != null) {
                outcomes[id] = partnerOutcome(snapshot = snapshot, requested = target, state = state)
            } else {
                candidates[id] = checkNotNull(snapshot)
            }
        }
        // One cache query per announced source language (the key of a cache row contains it).
        val cached = HashMap<Uuid, Map<TranslatableField, String>>()
        candidates.entries.groupBy({ it.value.sourceLang }, { it.key to it.value.hashes }).forEach { (lang, entries) ->
            val found =
                withContext(Dispatchers.IO) {
                    transaction {
                        ContentTranslationStore.findAllForMany(
                            type = TranslatableContentType.PARTNER_EVENT,
                            hashesById = entries.toMap(),
                            sourceLang = lang,
                            targetLang = target,
                        )
                    }
                }
            cached.putAll(found)
        }

        fun translated(
            snapshot: Snapshot,
            translations: Map<TranslatableField, String>,
        ) = TranslationOutcome(
            deliveredLang = target,
            sourceLang = snapshot.sourceLang,
            requestedLang = target,
            state = TranslationState.TRANSLATED,
            fields = snapshot.fields + translations,
        )

        val jobs = LinkedHashMap<Uuid, Deferred<JobResult>>()
        var started = 0
        var spendAnswer: Boolean? = null
        for ((id, snapshot) in candidates) {
            val have = cached[id] ?: emptyMap()
            val missing = snapshot.hashes.filterKeys { it !in have }
            if (missing.isEmpty()) {
                outcomes[id] = translated(snapshot, have)
                continue
            }
            val key =
                FlightKey(
                    type = TranslatableContentType.PARTNER_EVENT,
                    id = id,
                    sourceLang = snapshot.sourceLang,
                    targetLang = target,
                    hashes = missing,
                )
            val pending = partnerOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING)
            val cooldown = cooldownUntil[key]
            if (cooldown != null) {
                if (now() < cooldown) {
                    outcomes[id] = pending
                    continue
                }
                cooldownUntil.remove(key, cooldown)
            }
            val running = startOrJoin(key = key, snapshot = snapshot, allowCreate = false)
            if (running != null) {
                jobs[id] = running
                continue
            }
            if (started >= maxNewJobs) {
                outcomes[id] = pending
                continue
            }
            val allowed = spendAnswer ?: maySpend().also { spendAnswer = it }
            val job = if (allowed) startOrJoin(key = key, snapshot = snapshot, allowCreate = true) else null
            if (job == null) {
                outcomes[id] = pending
                continue
            }
            started++
            jobs[id] = job
        }
        val deadline = TimeSource.Monotonic.markNow() + maxOf(0L, minOf(waitMs ?: config.waitTimeoutMs, config.waitTimeoutMs)).milliseconds
        for ((id, job) in jobs) {
            val snapshot = candidates.getValue(id)
            val remainingMs = (-deadline.elapsedNow()).inWholeMilliseconds
            val result = awaitJob(job = job, timeoutMs = remainingMs)
            outcomes[id] =
                if (result is JobResult.Translated) {
                    translated(snapshot, (cached[id] ?: emptyMap()) + result.fields)
                } else {
                    partnerOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING)
                }
        }
        return PartnerTranslationBatch(outcomes = ids.associateWith { outcomes.getValue(it) }, newJobsStarted = started)
    }

    /**
     * V1.9.351 (T5c): the batch form for the TITLES of partner auction hints ([keys] = `translation_key` of hints the caller is about to show,
     * distinct, at most [MAX_PARTNER_KEYS]). Same contract as [translatePartnerEvents] (never throws for an operational reason, [maySpend] asked
     * at most once, one wait budget, the extra [partnerBudget]) with the gates of [decidePartnerAuction]. Not operational or the auction switch
     * off: every entry is [TranslationState.DISABLED] and neither the hints nor the cache are read.
     */
    suspend fun translatePartnerAuctions(
        keys: List<Uuid>,
        target: String,
        maySpend: () -> Boolean,
        maxNewJobs: Int = MAX_NEW_JOBS_PER_CALL,
        waitMs: Long? = null,
    ): PartnerTranslationBatch {
        require(target in TranslationLanguages.SUPPORTED) { "unsupported target language" }
        val ids = keys.distinct().take(MAX_PARTNER_KEYS)

        fun disabled() =
            PartnerTranslationBatch(
                outcomes = ids.associateWith { partnerOutcome(snapshot = null, requested = target, state = TranslationState.DISABLED) },
                newJobsStarted = 0,
            )
        if (!operational || ids.isEmpty()) return disabled()
        val (enabled, snapshots) = withContext(Dispatchers.IO) { transaction { loadPartnerAuctionSnapshots(ids) } }
        if (!enabled) return disabled()
        val outcomes = LinkedHashMap<Uuid, TranslationOutcome>()
        val candidates = LinkedHashMap<Uuid, Snapshot>()
        for (id in ids) {
            val snapshot = snapshots[id]
            val state = decidePartnerAuction(snapshot = snapshot, requested = target)
            if (state != null) {
                outcomes[id] = partnerOutcome(snapshot = snapshot, requested = target, state = state)
            } else {
                candidates[id] = checkNotNull(snapshot)
            }
        }
        val cached = HashMap<Uuid, Map<TranslatableField, String>>()
        candidates.entries.groupBy({ it.value.sourceLang }, { it.key to it.value.hashes }).forEach { (lang, entries) ->
            val found =
                withContext(Dispatchers.IO) {
                    transaction {
                        ContentTranslationStore.findAllForMany(
                            type = TranslatableContentType.PARTNER_AUCTION,
                            hashesById = entries.toMap(),
                            sourceLang = lang,
                            targetLang = target,
                        )
                    }
                }
            cached.putAll(found)
        }

        fun translated(
            snapshot: Snapshot,
            translations: Map<TranslatableField, String>,
        ) = TranslationOutcome(
            deliveredLang = target,
            sourceLang = snapshot.sourceLang,
            requestedLang = target,
            state = TranslationState.TRANSLATED,
            fields = snapshot.fields + translations,
        )

        val jobs = LinkedHashMap<Uuid, Deferred<JobResult>>()
        var started = 0
        var spendAnswer: Boolean? = null
        for ((id, snapshot) in candidates) {
            val have = cached[id] ?: emptyMap()
            val missing = snapshot.hashes.filterKeys { it !in have }
            if (missing.isEmpty()) {
                outcomes[id] = translated(snapshot, have)
                continue
            }
            val key =
                FlightKey(
                    type = TranslatableContentType.PARTNER_AUCTION,
                    id = id,
                    sourceLang = snapshot.sourceLang,
                    targetLang = target,
                    hashes = missing,
                )
            val pending = partnerOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING)
            val cooldown = cooldownUntil[key]
            if (cooldown != null) {
                if (now() < cooldown) {
                    outcomes[id] = pending
                    continue
                }
                cooldownUntil.remove(key, cooldown)
            }
            val running = startOrJoin(key = key, snapshot = snapshot, allowCreate = false)
            if (running != null) {
                jobs[id] = running
                continue
            }
            if (started >= maxNewJobs) {
                outcomes[id] = pending
                continue
            }
            val allowed = spendAnswer ?: maySpend().also { spendAnswer = it }
            val job = if (allowed) startOrJoin(key = key, snapshot = snapshot, allowCreate = true) else null
            if (job == null) {
                outcomes[id] = pending
                continue
            }
            started++
            jobs[id] = job
        }
        val deadline = TimeSource.Monotonic.markNow() + maxOf(0L, minOf(waitMs ?: config.waitTimeoutMs, config.waitTimeoutMs)).milliseconds
        for ((id, job) in jobs) {
            val snapshot = candidates.getValue(id)
            val remainingMs = (-deadline.elapsedNow()).inWholeMilliseconds
            val result = awaitJob(job = job, timeoutMs = remainingMs)
            outcomes[id] =
                if (result is JobResult.Translated) {
                    translated(snapshot, (cached[id] ?: emptyMap()) + result.fields)
                } else {
                    partnerOutcome(snapshot = snapshot, requested = target, state = TranslationState.PENDING)
                }
        }
        return PartnerTranslationBatch(outcomes = ids.associateWith { outcomes.getValue(it) }, newJobsStarted = started)
    }

    /** The auction switch (main AND auction) plus the snapshots of the hints with these [keys]. Absent key = no received hint. */
    private fun loadPartnerAuctionSnapshots(keys: List<Uuid>): Pair<Boolean, Map<Uuid, Snapshot>> {
        val enabled = OrganizationTranslationSwitch.loadAuction().effective
        val facts = AuctionReceivedStore.translationFacts(keys = keys, now = DbClock.nowLocalDateTime())
        return enabled to
            facts.mapValues { (_, f) ->
                val fields = PartnerAuctionTranslationSource.fields(title = f.title)
                Snapshot(
                    isPublic = f.visible,
                    consent = f.consent,
                    consentAt = null,
                    // "" = unknown: never a key of a cache row, never sent to the model.
                    sourceLang = f.sourceLang?.takeIf { it in TranslationLanguages.SUPPORTED } ?: "",
                    fields = fields,
                    hashes = PartnerAuctionTranslationSource.hashes(fields),
                    orgEnabled = enabled,
                    // The partner who DELIVERED the hint pays the partner budget; there is no chain, only hop 1 is ever translated.
                    partner =
                        PartnerFacts(
                            rootPartnerId = f.sourcePartnerId,
                            originHost = f.originHost,
                            rootAllowed = f.partnerAllowed,
                            chainAllowed = true,
                            textAcceptable =
                                PartnerTranslationGuard.storedTextAcceptable(
                                    text = f.title,
                                    maxCodePoints = AuctionFederationLimits.TITLE_MAX,
                                ),
                        ),
                    hintHops = f.hops,
                )
            }
    }

    /** The gates of a partner auction title, in this order -- the first one that is red ends the check. `null` = may be translated. */
    private fun decidePartnerAuction(
        snapshot: Snapshot?,
        requested: String,
    ): TranslationState? {
        val partner = snapshot?.partner
        return when {
            !operational || snapshot?.orgEnabled == false -> TranslationState.DISABLED
            snapshot == null || partner == null -> TranslationState.NOT_FOUND
            !snapshot.isPublic -> TranslationState.NOT_PUBLIC
            snapshot.hintHops != 1 -> TranslationState.HOP_NOT_DIRECT
            !partner.rootAllowed -> TranslationState.PARTNER_NOT_ALLOWED
            !snapshot.consent -> TranslationState.NO_CONSENT
            snapshot.sourceLang.isEmpty() -> TranslationState.UNKNOWN_LANGUAGE
            requested == snapshot.sourceLang -> TranslationState.SAME_LANGUAGE
            !partner.textAcceptable -> TranslationState.NOT_TRANSLATABLE
            snapshot.hashes.isEmpty() -> TranslationState.SAME_LANGUAGE
            else -> null
        }
    }

    /** The write-time twin of [decidePartnerAuction]. */
    private fun stillAllowedPartnerAuction(
        key: FlightKey,
        snapshot: Snapshot,
        current: Snapshot,
    ): Boolean =
        decidePartnerAuction(snapshot = current, requested = key.targetLang) == null &&
            current.partner?.rootPartnerId == snapshot.partner?.rootPartnerId &&
            current.sourceLang == key.sourceLang &&
            key.hashes.all { (field, hash) -> current.hashes[field] == hash }

    /**
     * V1.9.347 (T6): the gates of a carpool note, in this order -- the first one that is red ends the check. `null` = the note may be translated
     * (cache lookup / job). The order is pinned by `CarpoolTranslationCoreTest`.
     */
    private fun decideCarpool(
        snapshot: Snapshot?,
        requested: String,
        viewerMemberId: Uuid,
    ): TranslationState? {
        val carpool = snapshot?.carpool
        return when {
            !operational || snapshot?.orgEnabled == false -> TranslationState.DISABLED
            snapshot == null || carpool == null -> TranslationState.NOT_FOUND
            carpool.authorId == viewerMemberId -> TranslationState.OWN_CONTENT
            !snapshot.isPublic -> TranslationState.NOT_OPEN
            requested == snapshot.sourceLang -> TranslationState.SAME_LANGUAGE
            !snapshot.consent -> TranslationState.NO_CONSENT
            !carpool.textAcceptable -> TranslationState.NOT_TRANSLATABLE
            snapshot.hashes.isEmpty() -> TranslationState.SAME_LANGUAGE
            else -> null
        }
    }

    /** The outcome of a carpool entry that is NOT translated: the original note (never the text of a trip that is not open any more). */
    private fun carpoolOutcome(
        snapshot: Snapshot?,
        requested: String,
        state: TranslationState,
        source: String,
    ): TranslationOutcome =
        TranslationOutcome(
            deliveredLang = source,
            sourceLang = source,
            requestedLang = requested,
            state = state,
            fields =
                if (snapshot == null || state == TranslationState.NOT_OPEN || state == TranslationState.DISABLED) {
                    emptyMap()
                } else {
                    snapshot.fields
                },
        )

    /** ONE read of the carpool switches plus the snapshots of the trips [ids]. Absent id = no such trip. Only the columns the rules need are read. */
    private fun loadCarpoolSnapshots(ids: List<Uuid>): Pair<OrganizationTranslationSwitch.CarpoolSettings, Map<Uuid, Snapshot>> {
        val settings = OrganizationTranslationSwitch.loadCarpool()
        if (ids.isEmpty()) return settings to emptyMap()
        val sourceLang = TranslationLanguages.normalizeSource(settings.contentLanguage)
        val today = OrganizationTimeZone.today()
        val rows =
            CarpoolPostingTable
                .select(
                    CarpoolPostingTable.id,
                    CarpoolPostingTable.authorMemberId,
                    CarpoolPostingTable.departureDate,
                    CarpoolPostingTable.notes,
                    CarpoolPostingTable.translationConsent,
                    CarpoolPostingTable.translationConsentAt,
                ).where { CarpoolPostingTable.id inList ids }
                .toList()
        return settings to
            rows.associate { row ->
                val fields = CarpoolTranslationSource.fields(row[CarpoolPostingTable.notes])
                row[CarpoolPostingTable.id] to
                    Snapshot(
                        isPublic = CarpoolTranslationEligibility.isOpen(row = row, today = today),
                        consent = row[CarpoolPostingTable.translationConsent],
                        consentAt = row[CarpoolPostingTable.translationConsentAt],
                        sourceLang = sourceLang,
                        fields = fields,
                        hashes = CarpoolTranslationSource.hashes(fields),
                        orgEnabled = settings.effective,
                        carpool =
                            CarpoolFacts(
                                authorId = row[CarpoolPostingTable.authorMemberId],
                                textAcceptable = CarpoolTranslationSource.acceptable(row[CarpoolPostingTable.notes]),
                            ),
                    )
            }
    }

    /** The write-time twin of [decideCarpool]: every gate that can change while a job runs, compared with what the job was started for. */
    private fun stillAllowedCarpool(
        key: FlightKey,
        snapshot: Snapshot,
        current: Snapshot,
    ): Boolean =
        current.orgEnabled &&
            current.isPublic &&
            current.consent &&
            current.consentAt == snapshot.consentAt &&
            current.carpool?.textAcceptable == true &&
            current.sourceLang == key.sourceLang &&
            key.hashes.all { (field, hash) -> current.hashes[field] == hash }

    /**
     * V1.9.348 (T5b): the gates of an auction text, in this order -- the first one that is red ends the check. `null` = title and description may be
     * translated (cache lookup / job). The order is pinned by `AuctionTranslationCoreTest`.
     */
    private fun decideAuction(
        snapshot: Snapshot?,
        requested: String,
        viewerMemberId: Uuid,
    ): TranslationState? {
        val auction = snapshot?.auction
        return when {
            !operational || snapshot?.orgEnabled == false -> TranslationState.DISABLED
            snapshot == null || auction == null -> TranslationState.NOT_FOUND
            auction.sellerId == viewerMemberId -> TranslationState.OWN_CONTENT
            !snapshot.isPublic -> TranslationState.NOT_OPEN
            requested == snapshot.sourceLang -> TranslationState.SAME_LANGUAGE
            !snapshot.consent -> TranslationState.NO_CONSENT
            !auction.textAcceptable -> TranslationState.NOT_TRANSLATABLE
            snapshot.hashes.isEmpty() -> TranslationState.SAME_LANGUAGE
            else -> null
        }
    }

    /** The outcome of an auction entry that is NOT translated: the original (never the text of an auction that is not open any more). */
    private fun auctionOutcome(
        snapshot: Snapshot?,
        requested: String,
        state: TranslationState,
        source: String,
    ): TranslationOutcome =
        TranslationOutcome(
            deliveredLang = source,
            sourceLang = source,
            requestedLang = requested,
            state = state,
            fields =
                if (snapshot == null || state == TranslationState.NOT_OPEN || state == TranslationState.DISABLED) {
                    emptyMap()
                } else {
                    snapshot.fields
                },
        )

    /** ONE read of the auction switches plus the snapshots of the auctions [ids]. Absent id = no such auction. Only the columns the rules need are read. */
    private fun loadAuctionSnapshots(ids: List<Uuid>): Pair<OrganizationTranslationSwitch.AuctionSettings, Map<Uuid, Snapshot>> {
        val settings = OrganizationTranslationSwitch.loadAuction()
        if (ids.isEmpty()) return settings to emptyMap()
        val sourceLang = TranslationLanguages.normalizeSource(settings.contentLanguage)
        val now = DbClock.nowLocalDateTime()
        val rows =
            AuctionTable
                .select(
                    AuctionTable.id,
                    AuctionTable.sellerMemberId,
                    AuctionTable.status,
                    AuctionTable.endsAt,
                    AuctionTable.title,
                    AuctionTable.description,
                    AuctionTable.translationConsent,
                    AuctionTable.translationConsentAt,
                ).where { AuctionTable.id inList ids }
                .toList()
        return settings to
            rows.associate { row ->
                val fields = AuctionTranslationSource.fields(title = row[AuctionTable.title], description = row[AuctionTable.description])
                row[AuctionTable.id] to
                    Snapshot(
                        isPublic = AuctionTranslationEligibility.isTranslatable(row = row, now = now),
                        consent = row[AuctionTable.translationConsent],
                        consentAt = row[AuctionTable.translationConsentAt],
                        sourceLang = sourceLang,
                        fields = fields,
                        hashes = AuctionTranslationSource.hashes(fields),
                        orgEnabled = settings.effective,
                        auction =
                            AuctionFacts(
                                sellerId = row[AuctionTable.sellerMemberId],
                                textAcceptable =
                                    AuctionTranslationSource.acceptable(
                                        title = row[AuctionTable.title],
                                        description = row[AuctionTable.description],
                                    ),
                            ),
                    )
            }
    }

    /** The write-time twin of [decideAuction]: every gate that can change while a job runs, compared with what the job was started for. */
    private fun stillAllowedAuction(
        key: FlightKey,
        snapshot: Snapshot,
        current: Snapshot,
    ): Boolean =
        current.orgEnabled &&
            current.isPublic &&
            current.consent &&
            current.consentAt == snapshot.consentAt &&
            current.auction?.textAcceptable == true &&
            current.sourceLang == key.sourceLang &&
            key.hashes.all { (field, hash) -> current.hashes[field] == hash }

    /** The outcome of a partner entry that is NOT translated: the original (an empty source language = unknown), never fields of a hidden event. */
    private fun partnerOutcome(
        snapshot: Snapshot?,
        requested: String,
        state: TranslationState,
    ): TranslationOutcome {
        val source = snapshot?.sourceLang.orEmpty()
        return TranslationOutcome(
            deliveredLang = source,
            sourceLang = source,
            requestedLang = requested,
            state = state,
            fields = if (state == TranslationState.NOT_PUBLIC || snapshot == null) emptyMap() else snapshot.fields,
        )
    }

    /**
     * The terminal state of the shared decision rules, or `null` when the content may be translated (cache lookup / job). ONE place for
     * [translateEvent] and [translateEvents], so the rules cannot drift apart.
     */
    private fun decide(
        snapshot: Snapshot?,
        requested: String,
    ): TranslationState? =
        when {
            snapshot == null -> TranslationState.NOT_FOUND
            !snapshot.isPublic -> TranslationState.NOT_PUBLIC
            requested == snapshot.sourceLang -> TranslationState.SAME_LANGUAGE
            !snapshot.consent -> TranslationState.NO_CONSENT
            !operational || !snapshot.orgEnabled -> TranslationState.DISABLED
            snapshot.hashes.isEmpty() -> TranslationState.SAME_LANGUAGE
            else -> null
        }

    private fun originalOutcome(
        snapshot: Snapshot?,
        requested: String,
        state: TranslationState,
        sourceFallback: String = TranslationLanguages.normalizeSource(null),
    ): TranslationOutcome {
        val source = snapshot?.sourceLang ?: sourceFallback
        return TranslationOutcome(
            deliveredLang = source,
            sourceLang = source,
            requestedLang = requested,
            state = state,
            fields = if (state == TranslationState.NOT_PUBLIC) emptyMap() else snapshot?.fields ?: emptyMap(),
        )
    }

    /**
     * Waits for [job] at most [timeoutMs]. The job belongs to the service scope: a timeout or cancellation of THIS request only stops the
     * waiting, never the job. `null` = no usable result (slow, cancelled job).
     */
    private suspend fun awaitJob(
        job: Deferred<JobResult>,
        timeoutMs: Long,
    ): JobResult? =
        try {
            if (job.isCompleted) job.await() else withTimeoutOrNull(timeoutMs) { job.await() }
        } catch (e: CancellationException) {
            // Either THIS request was cancelled (then it must stop) or only the job was (cancelInFlight): the answer is "pending".
            currentCoroutineContext().ensureActive()
            null
        }

    /**
     * Best effort: cancels running jobs of this content. The real guarantee against a late write is the re-check under the row lock (see class
     * KDoc, point 3).
     */
    fun cancelInFlight(
        type: TranslatableContentType,
        id: Uuid,
    ) {
        val victims = synchronized(flightLock) { inFlight.filterKeys { it.type == type && it.id == id }.values.toList() }
        victims.forEach { it.cancel() }
    }

    /** V1.9.351: [cancelInFlight] for a partner auction hint (so only this class and the cleanup name the content type). */
    fun cancelPartnerAuction(key: Uuid) = cancelInFlight(type = TranslatableContentType.PARTNER_AUCTION, id = key)

    override fun close() {
        scope.cancel()
    }

    private fun startOrJoin(
        key: FlightKey,
        snapshot: Snapshot,
        allowCreate: Boolean,
    ): Deferred<JobResult>? {
        var created: Deferred<JobResult>? = null
        val deferred =
            synchronized(flightLock) {
                inFlight[key] ?: run {
                    if (!allowCreate || inFlight.size >= MAX_IN_FLIGHT) return@synchronized null
                    val job = scope.async(start = CoroutineStart.LAZY) { runJob(key = key, snapshot = snapshot) }
                    inFlight[key] = job
                    job.invokeOnCompletion { synchronized(flightLock) { inFlight.remove(key, job) } }
                    created = job
                    job
                }
            }
        created?.start()
        return deferred
    }

    private suspend fun runJob(
        key: FlightKey,
        snapshot: Snapshot,
    ): JobResult {
        val started = now()
        val sources = key.hashes.keys.associateWith { snapshot.fields.getValue(it) }
        val chars = sources.values.sumOf { it.length }
        val result =
            try {
                execute(key = key, snapshot = snapshot, sources = sources, chars = chars)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                JobResult.Failed("internal")
            }
        if (result is JobResult.Failed) {
            recordCooldown(
                key = key,
                duration =
                    when {
                        result.reason == "budget" -> BUDGET_COOLDOWN
                        // A text the model refuses or cannot answer correctly will not do better in ten minutes: a partner controls its own text.
                        // V1.9.347: the same holds for a carpool note (bound to its hash: an edit is a new key).
                        (
                            key.type == TranslatableContentType.PARTNER_EVENT ||
                                key.type == TranslatableContentType.CARPOOL ||
                                key.type == TranslatableContentType.AUCTION ||
                                key.type == TranslatableContentType.PARTNER_AUCTION
                        ) &&
                            result.reason in setOf("invalid-answer", "too-large") -> PARTNER_INVALID_COOLDOWN
                        else -> FAILURE_COOLDOWN
                    },
            )
        }
        val millis = (now() - started).inWholeMilliseconds
        // Never the host, the text, the key or a language code of a partner: counts and enum names only.
        val label =
            when (key.type) {
                TranslatableContentType.PARTNER_EVENT -> "partner_event"
                TranslatableContentType.CARPOOL -> "carpool"
                TranslatableContentType.AUCTION -> "auction"
                TranslatableContentType.PARTNER_AUCTION -> "partner_auction"
                else -> "event"
            }
        logger.info { "translation $label fields=${sources.size} chars=$chars result=${result::class.simpleName} ms=$millis" }
        return result
    }

    private suspend fun execute(
        key: FlightKey,
        snapshot: Snapshot,
        sources: Map<TranslatableField, String>,
        chars: Int,
    ): JobResult {
        val client = llm ?: return JobResult.Failed("disabled")
        // A request that missed the cache just before an identical job finished (or another instance stored the rows) must not call the model again.
        val already =
            withContext(Dispatchers.IO) {
                transaction {
                    ContentTranslationStore.findAll(
                        type = key.type,
                        id = key.id,
                        sourceLang = key.sourceLang,
                        targetLang = key.targetLang,
                        hashes = key.hashes,
                    )
                }
            }
        if (already.keys == key.hashes.keys) return JobResult.Translated(already)
        if (chars > config.maxSourceCharsPerContent) return JobResult.Failed("too-large")
        snapshot.partner?.let { partner ->
            if (!partnerBudget.tryReserveJob(originHost = partner.originHost, rootId = partner.rootPartnerId, chars = chars)) {
                return JobResult.Failed("partner-budget")
            }
        }
        if (!budget.tryReserve(chars)) {
            // Nothing was sent: the partner must not pay for a refusal of the global budget.
            snapshot.partner?.let { partner ->
                partnerBudget.releaseJob(originHost = partner.originHost, rootId = partner.rootPartnerId, chars = chars)
            }
            return JobResult.Failed("budget")
        }

        val masked =
            sources.mapValues { (_, text) ->
                TranslationValidator.SourceField(
                    original = text,
                    // Phone numbers travel as tokens only for a carpool note (members put them into the free text); events stay byte-identical.
                    masked = LinkPlaceholders.mask(text = text, maskPhones = key.type == TranslatableContentType.CARPOOL),
                )
            }
        val request =
            LlmRequest(
                systemPrompt = TranslationPrompt.systemPrompt(sourceLang = key.sourceLang, targetLang = key.targetLang),
                userContent = TranslationPrompt.userContent(masked.mapValues { it.value.masked.text }),
                maxOutputTokens = TranslationPrompt.maxOutputTokens(configMax = config.maxOutputTokens, sourceChars = chars),
            )
        // Consent, visibility and hashes are re-checked right before the text leaves the server: a job may have waited minutes for a permit.
        val answer =
            callPermits.withPermit {
                val stillValid =
                    withContext(Dispatchers.IO) {
                        transaction {
                            when (key.type) {
                                TranslatableContentType.PARTNER_EVENT ->
                                    loadPartnerSnapshots(listOf(key.id))
                                        .second[key.id]
                                        ?.let { stillAllowedPartner(key = key, snapshot = snapshot, current = it) } ?: false
                                TranslatableContentType.CARPOOL ->
                                    loadCarpoolSnapshots(listOf(key.id))
                                        .second[key.id]
                                        ?.let { stillAllowedCarpool(key = key, snapshot = snapshot, current = it) } ?: false
                                TranslatableContentType.AUCTION ->
                                    loadAuctionSnapshots(listOf(key.id))
                                        .second[key.id]
                                        ?.let { stillAllowedAuction(key = key, snapshot = snapshot, current = it) } ?: false
                                TranslatableContentType.PARTNER_AUCTION ->
                                    loadPartnerAuctionSnapshots(listOf(key.id))
                                        .second[key.id]
                                        ?.let { stillAllowedPartnerAuction(key = key, snapshot = snapshot, current = it) } ?: false
                                else ->
                                    EventStore
                                        .getEventOrNull(
                                            key.id,
                                        )?.let { stillAllowed(key = key, snapshot = snapshot, current = currentSnapshot(row = it)) }
                                        ?: false
                            }
                        }
                    }
                if (!stillValid) return JobResult.Stale
                client.complete(request)
            }
        val raw =
            when (answer) {
                is LlmResult.Success -> answer.text
                is LlmResult.Failure -> return JobResult.Failed("llm-${answer.kind.name.lowercase()}")
            }
        val validated =
            TranslationValidator.validate(source = masked, raw = raw, policy = policyFor(key.type))
                ?: return JobResult.Failed("invalid-answer")
        return withContext(Dispatchers.IO) { store(key = key, snapshot = snapshot, translations = validated) }
    }

    /** Re-check under the event row lock, then store. Everything that does not hold any more discards the result. */
    private fun store(
        key: FlightKey,
        snapshot: Snapshot,
        translations: Map<TranslatableField, String>,
    ): JobResult =
        transaction {
            if (key.type == TranslatableContentType.AUCTION) {
                // Lock order: the auction row first (read and lock only: a job never settles an overdue auction), content_translation LAST.
                AuctionTranslationCleanup.lockAuction(key.id) ?: return@transaction JobResult.Stale
                val current = loadAuctionSnapshots(listOf(key.id)).second[key.id] ?: return@transaction JobResult.Stale
                if (!stillAllowedAuction(key = key, snapshot = snapshot, current = current)) return@transaction JobResult.Stale
            } else if (key.type == TranslatableContentType.PARTNER_AUCTION) {
                // Lock order: the partner row of the source first (every switch-off and every pull result takes it), content_translation LAST.
                val source = snapshot.partner?.rootPartnerId ?: return@transaction JobResult.Stale
                PartnerServerStore.lockPartner(source) ?: return@transaction JobResult.Stale
                val current = loadPartnerAuctionSnapshots(listOf(key.id)).second[key.id] ?: return@transaction JobResult.Stale
                if (!stillAllowedPartnerAuction(key = key, snapshot = snapshot, current = current)) return@transaction JobResult.Stale
            } else if (key.type == TranslatableContentType.CARPOOL) {
                // Lock order: the trip row first, content_translation LAST.
                CarpoolParticipations.lockPosting(key.id) ?: return@transaction JobResult.Stale
                val current = loadCarpoolSnapshots(listOf(key.id)).second[key.id] ?: return@transaction JobResult.Stale
                if (!stillAllowedCarpool(key = key, snapshot = snapshot, current = current)) return@transaction JobResult.Stale
            } else if (key.type == TranslatableContentType.PARTNER_EVENT) {
                // Lock order: the ROOT partner row first (every switch-off and every fetch result takes it), content_translation LAST.
                val root = snapshot.partner?.rootPartnerId ?: return@transaction JobResult.Stale
                PartnerServerStore.lockPartner(root) ?: return@transaction JobResult.Stale
                val current = loadPartnerSnapshots(listOf(key.id)).second[key.id] ?: return@transaction JobResult.Stale
                if (!stillAllowedPartner(key = key, snapshot = snapshot, current = current)) return@transaction JobResult.Stale
            } else {
                val row = EventStore.lockEventForUpdate(key.id) ?: return@transaction JobResult.Stale
                val current = currentSnapshot(row = row)
                if (!stillAllowed(key = key, snapshot = snapshot, current = current)) return@transaction JobResult.Stale
            }
            ContentTranslationStore.insertIgnoringDuplicates(
                translations.map { (field, text) ->
                    ContentTranslationRow(
                        contentType = key.type,
                        contentId = key.id,
                        field = field,
                        sourceSha256 = key.hashes.getValue(field),
                        sourceLang = key.sourceLang,
                        targetLang = key.targetLang,
                        translatedText = text,
                        modelProfile = modelProfile,
                    )
                },
            )
            JobResult.Translated(translations)
        }

    private fun stillAllowed(
        key: FlightKey,
        snapshot: Snapshot,
        current: Snapshot,
    ): Boolean =
        current.orgEnabled &&
            current.isPublic &&
            current.consent &&
            current.consentAt == snapshot.consentAt &&
            current.sourceLang == key.sourceLang &&
            key.hashes.all { (field, hash) -> current.hashes[field] == hash }

    /** The write-time twin of [decidePartner]: every gate that can change while a job runs, compared with what the job was started for. */
    private fun stillAllowedPartner(
        key: FlightKey,
        snapshot: Snapshot,
        current: Snapshot,
    ): Boolean =
        current.orgEnabled &&
            current.isPublic &&
            current.consent &&
            current.partner != null &&
            current.partner.rootAllowed &&
            current.partner.chainAllowed &&
            current.partner.textAcceptable &&
            current.partner.rootPartnerId == snapshot.partner?.rootPartnerId &&
            current.sourceLang == key.sourceLang &&
            key.hashes.all { (field, hash) -> current.hashes[field] == hash }

    /** ONE read of the organisation switch plus the snapshots of the partner events with these [keys]. Absent key = no cached event. */
    private fun loadPartnerSnapshots(keys: List<Uuid>): Pair<Boolean, Map<Uuid, Snapshot>> {
        val (_, orgEnabled) = loadSettings()
        val facts = PartnerEventDisplay.loadTranslationFacts(keys = keys, nowUtc = DbClock.nowLocalDateTime())
        return orgEnabled to
            facts.mapValues { (_, f) ->
                val fields = PartnerEventTranslationSource.fields(title = f.title, summary = f.summary)
                Snapshot(
                    isPublic = f.visible,
                    consent = f.consent,
                    consentAt = null,
                    // "" = unknown: never a key of a cache row, never sent to the model (decidePartner stops before).
                    sourceLang = f.sourceLang?.takeIf { it in TranslationLanguages.SUPPORTED } ?: "",
                    fields = fields,
                    hashes = PartnerEventTranslationSource.hashes(fields),
                    orgEnabled = orgEnabled,
                    partner =
                        PartnerFacts(
                            rootPartnerId = f.rootPartnerId,
                            originHost = f.originHost,
                            rootAllowed = f.rootAllowed,
                            chainAllowed = f.chainAllowed,
                            textAcceptable =
                                PartnerTranslationGuard.storedTextAcceptable(text = f.title, maxCodePoints = TITLE_MAX) &&
                                    PartnerTranslationGuard.storedTextAcceptable(text = f.summary, maxCodePoints = SUMMARY_MAX),
                        ),
                )
            }
    }

    /**
     * The gates of a partner event, in this order -- the first one that is red ends the check. Own function: [decide] (events) stays untouched.
     * `null` = the content may be translated (cache lookup / job).
     */
    private fun decidePartner(
        snapshot: Snapshot?,
        requested: String,
    ): TranslationState? {
        val partner = snapshot?.partner
        return when {
            !operational || snapshot?.orgEnabled == false -> TranslationState.DISABLED
            snapshot == null || partner == null -> TranslationState.NOT_FOUND
            !snapshot.isPublic -> TranslationState.NOT_PUBLIC
            !partner.rootAllowed || !partner.chainAllowed -> TranslationState.PARTNER_NOT_ALLOWED
            !snapshot.consent -> TranslationState.NO_CONSENT
            snapshot.sourceLang.isEmpty() -> TranslationState.UNKNOWN_LANGUAGE
            requested == snapshot.sourceLang -> TranslationState.SAME_LANGUAGE
            !partner.textAcceptable -> TranslationState.NOT_TRANSLATABLE
            snapshot.hashes.isEmpty() -> TranslationState.SAME_LANGUAGE
            else -> null
        }
    }

    /** The structure/number rules per content type: carpool notes are strict about numbers, units, times and dates; everything else is plain text. */
    private fun policyFor(type: TranslatableContentType): StructurePolicy =
        when (type) {
            TranslatableContentType.CARPOOL -> StructurePolicy.CARPOOL
            // V1.9.348 (T5b): numbers, units and currencies of an offer must survive the translation exactly (AuctionCommerceCheck).
            TranslatableContentType.AUCTION, TranslatableContentType.PARTNER_AUCTION -> StructurePolicy.COMMERCE
            else -> StructurePolicy.PLAIN_TEXT
        }

    private fun recordCooldown(
        key: FlightKey,
        duration: Duration,
    ) {
        if (cooldownUntil.size >= MAX_COOLDOWN_ENTRIES) {
            val current = now()
            cooldownUntil.entries.removeIf { it.value <= current }
            if (cooldownUntil.size >= MAX_COOLDOWN_ENTRIES) cooldownUntil.clear()
        }
        // The 24 h entries of partner texts count against the same bound; the overflow rule below ("clear") also forgets them. Accepted: the
        // per-origin / per-root limit of [TranslationPartnerBudget] still bounds what a partner can make us spend.
        cooldownUntil[key] = now() + duration
    }

    private class SiblingHit(
        val lineRoot: Uuid?,
        val fields: Map<TranslatableField, String>?,
    )

    /**
     * V1.9.356 -- before a NEW job: does another occurrence of the same series line, with consent, already hold rows for exactly these source
     * hashes and this language pair? Then they are copied to [eventId] under the SAME locked write path as a job result (event row lock;
     * visibility, consent, generation, hashes and switches of the TARGET re-checked). No provider call. "One job is one event" stays true.
     */
    private suspend fun seriesSiblingHit(
        eventId: Uuid,
        target: String,
        snapshot: Snapshot,
        missing: Map<TranslatableField, String>,
    ): SiblingHit =
        withContext(Dispatchers.IO) {
            transaction {
                val seriesId =
                    EventStore.getEventOrNull(eventId)?.get(EventTable.seriesId)
                        ?: return@transaction SiblingHit(lineRoot = null, fields = null)
                val lineage = EventSeriesLineage.load(seriesId)
                val siblings =
                    EventSeriesLineage
                        .rowsOf(lineage)
                        .filter { it[EventTable.id] != eventId && it[EventTable.translationConsent] }
                        .map { it[EventTable.id] }
                val hit =
                    ContentTranslationStore
                        .findAllForMany(
                            type = TranslatableContentType.EVENT,
                            hashesById = siblings.associateWith { missing },
                            sourceLang = snapshot.sourceLang,
                            targetLang = target,
                        ).values
                        .firstOrNull { it.keys.containsAll(missing.keys) }
                        ?: return@transaction SiblingHit(lineRoot = lineage.rootId, fields = null)
                EventStore.lockEventForUpdate(eventId) ?: return@transaction SiblingHit(lineRoot = lineage.rootId, fields = null)
                val locked = currentSnapshot(row = EventStore.getEventOrThrow(eventId))
                val flight =
                    FlightKey(
                        type = TranslatableContentType.EVENT,
                        id = eventId,
                        sourceLang = snapshot.sourceLang,
                        targetLang = target,
                        hashes = missing,
                    )
                if (!stillAllowed(key = flight, snapshot = snapshot, current = locked)) {
                    return@transaction SiblingHit(lineRoot = lineage.rootId, fields = null)
                }
                val copied = hit.filterKeys { it in missing }
                ContentTranslationStore.insertIgnoringDuplicates(
                    copied.map { (field, text) ->
                        ContentTranslationRow(
                            contentType = TranslatableContentType.EVENT,
                            contentId = eventId,
                            field = field,
                            sourceSha256 = missing.getValue(field),
                            sourceLang = snapshot.sourceLang,
                            targetLang = target,
                            translatedText = text,
                            modelProfile = modelProfile,
                        )
                    },
                )
                SiblingHit(lineRoot = lineage.rootId, fields = copied)
            }
        }

    private fun loadSnapshot(eventId: Uuid): Snapshot? {
        val row = EventStore.getEventOrNull(eventId) ?: return null
        return currentSnapshot(row = row)
    }

    /** All snapshots in ONE query plus the content language (read once). Unknown ids are absent from the map. */
    private fun loadSnapshots(ids: List<Uuid>): Pair<String, Map<Uuid, Snapshot>> {
        val (sourceLang, orgEnabled) = loadSettings()
        if (ids.isEmpty()) return sourceLang to emptyMap()
        val rows = EventTable.selectAll().where { EventTable.id inList ids }.toList()
        return sourceLang to
            rows.associate { it[EventTable.id] to currentSnapshot(row = it, sourceLang = sourceLang, orgEnabled = orgEnabled) }
    }

    private fun loadSourceLang(): String = loadSettings().first

    /** Content language AND organisation switch in ONE read. */
    private fun loadSettings(): Pair<String, Boolean> {
        val (lang, enabled) = OrganizationTranslationSwitch.loadWithContentLanguage()
        return TranslationLanguages.normalizeSource(lang) to enabled
    }

    private fun currentSnapshot(
        row: ResultRow,
        sourceLang: String? = null,
        orgEnabled: Boolean? = null,
    ): Snapshot {
        val fields =
            EventTranslationSource.fields(
                title = row[EventTable.title],
                summary = row[EventTable.summary],
                description = row[EventTable.description],
                coverImageAlt = row[EventTable.coverImageAlt],
            )
        val settings = if (sourceLang == null || orgEnabled == null) loadSettings() else null
        val resolvedSourceLang = sourceLang ?: settings!!.first
        return Snapshot(
            isPublic = EventTranslationEligibility.isPublic(row),
            consent = row[EventTable.translationConsent],
            consentAt = row[EventTable.translationConsentAt],
            sourceLang = resolvedSourceLang,
            fields = fields,
            hashes = EventTranslationSource.hashes(fields),
            orgEnabled = orgEnabled ?: settings!!.second,
        )
    }

    internal companion object {
        const val MAX_IN_FLIGHT = 64

        /** Upper bound of NEW jobs one feed call may start, so a single call cannot take most of [MAX_IN_FLIGHT] (the feed fills up over several calls). */
        const val MAX_NEW_JOBS_PER_CALL = 8
        const val MAX_COOLDOWN_ENTRIES = 10_000
        private const val MAX_PARTNER_KEYS = 50

        /** V1.9.347 (T6): the carpool list shows at most 200 trips. */
        const val MAX_CARPOOL_IDS = 200

        /** V1.9.348 (T5b): the auction list shows at most 200 auctions (`AuctionService` list cap). */
        const val MAX_AUCTION_IDS = 200
        private const val MODEL_PROFILE_MAX = 200
        private const val TITLE_MAX = 200
        private const val SUMMARY_MAX = 300
        val FAILURE_COOLDOWN: Duration = 10.minutes

        /** V1.9.345: a partner text whose answer was invalid (or too large) is not tried again for a day (bounded by [MAX_COOLDOWN_ENTRIES], see [recordCooldown]). */
        val PARTNER_INVALID_COOLDOWN: Duration = 24.hours
        val BUDGET_COOLDOWN: Duration = 60.seconds
    }
}
