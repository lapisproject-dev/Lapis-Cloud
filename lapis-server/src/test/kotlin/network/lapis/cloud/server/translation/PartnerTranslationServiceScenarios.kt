package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.ai.llm.LlmFailureKind
import network.lapis.cloud.server.ai.llm.LlmResult
import network.lapis.cloud.server.partner.PartnerDisplayEpoch
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.translation.config.TranslateConfig
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * V1.9.345 (T4) -- scenarios of the partner-event translation of [TranslationService] on a real database (H2 and, tagged, Postgres): the whole gate
 * chain one by one, hostile texts and hostile model answers, the cost bounds, the races with a switch-off and with a refetch, single flight.
 */
abstract class PartnerTranslationServiceScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fixtures = PartnerTranslationFixtures()
        var clock = Instant.parse("2031-01-01T10:00:00Z")
        val services = mutableListOf<TranslationService>()

        fun newService(
            llm: ScriptedLlm?,
            config: TranslateConfig = TranslateConfig.operationalForTest(waitTimeoutMs = 20_000),
            partnerBudget: TranslationPartnerBudget = TranslationPartnerBudget(dailyChars = config.dailyCharBudget, now = { clock }),
            globalBudget: TranslationDailyBudget = TranslationDailyBudget(dailyChars = config.dailyCharBudget) { clock },
        ): TranslationService {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            return TranslationService(
                config = config,
                llm = llm,
                budget = globalBudget,
                scope = scope,
                now = { clock },
                partnerBudget = partnerBudget,
            ).also { services += it }
        }

        suspend fun TranslationService.one(
            key: Uuid,
            target: String = "en",
            spend: () -> Boolean = { true },
        ): TranslationOutcome = translatePartnerEvents(keys = listOf(key), target = target, maySpend = spend).outcomes.getValue(key)

        beforeSpec { db.activate() }
        beforeTest {
            db.assertActive()
            clock = Instant.parse("2031-01-01T10:00:00Z")
            fixtures.cleanup()
        }
        afterTest {
            services.forEach { it.close() }
            services.clear()
            fixtures.cleanup()
        }
        afterSpec { db.deactivate() }

        test(
            "a partner event is translated once, stored, and the next request is a cache hit; the prompt carries title and summary of ONE event only",
        ) {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val partner = fixtures.addPartner()
            val key = fixtures.key(partner = partner)
            val first = service.one(key)
            first.state shouldBe TranslationState.TRANSLATED
            first.fields.getValue(TranslatableField.TITLE) shouldBe "EN: Sommerfest"
            first.fields.getValue(TranslatableField.SUMMARY) shouldBe "EN: Ein Fest fuer alle"
            first.sourceLang shouldBe "de"
            fixtures.cachedRowsOf(key) shouldBe 2L
            val second = service.one(key)
            second.state shouldBe TranslationState.TRANSLATED
            llm.callCount shouldBe 1
            // only the two text fields, never place, url, host, name or the series
            val sent = Json.parseToJsonElement(llm.requests.single().userContent).jsonObject
            sent.keys.size shouldBe 2
            llm.requests.single().userContent shouldNotContain "beispiel.de"
            llm.requests.single().userContent shouldNotContain "Ort"
        }

        test("each partner event is its OWN job: two events never share a prompt") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val partner =
                fixtures.addPartner(
                    events = listOf(PartnerEventSpec(id = "e1", title = "Eins"), PartnerEventSpec(id = "e2", title = "Zwei")),
                )
            val batch =
                service.translatePartnerEvents(
                    keys = listOf(fixtures.key(partner = partner, eventId = "e1"), fixtures.key(partner = partner, eventId = "e2")),
                    target = "en",
                    maySpend = { true },
                )
            batch.outcomes.values.all { it.translated } shouldBe true
            llm.callCount shouldBe 2
            llm.requests
                .map { Json.parseToJsonElement(it.userContent).jsonObject["title"].toString() }
                .toSet()
                .size shouldBe 2
        }

        test("the gates, one by one, each ends the check without a model call") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val partner =
                fixtures.addPartner(
                    events =
                        listOf(
                            PartnerEventSpec(id = "ok"),
                            PartnerEventSpec(id = "noconsent", consent = false),
                            PartnerEventSpec(id = "nolang", lang = null),
                            PartnerEventSpec(id = "same", lang = "en"),
                        ),
                )
            service.one(fixtures.key(partner = partner, eventId = "noconsent")).state shouldBe TranslationState.NO_CONSENT
            service.one(fixtures.key(partner = partner, eventId = "nolang")).state shouldBe TranslationState.UNKNOWN_LANGUAGE
            service.one(fixtures.key(partner = partner, eventId = "same")).state shouldBe TranslationState.SAME_LANGUAGE
            service.one(Uuid.random()).state shouldBe TranslationState.NOT_FOUND
            fixtures.setAllowed(partner = partner, allowed = false)
            service.one(fixtures.key(partner = partner, eventId = "ok")).state shouldBe TranslationState.PARTNER_NOT_ALLOWED
            fixtures.setAllowed(partner = partner, allowed = true)
            transaction { OrganizationTranslationSwitch.set(false) }
            service.one(fixtures.key(partner = partner, eventId = "ok")).state shouldBe TranslationState.DISABLED
            llm.callCount shouldBe 0
            // an operator without a provider: DISABLED, nothing read
            val off = newService(llm = null, config = TranslateConfig.disabled())
            off.one(fixtures.key(partner = partner, eventId = "ok")).state shouldBe TranslationState.DISABLED
        }

        test("a partner row cached before V179 has no translation key and is never translated") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val partner = fixtures.addPartner()
            transaction {
                exec("UPDATE partner_event SET translation_key = NULL")
            }
            service.one(fixtures.key(partner = partner)).state shouldBe TranslationState.NOT_FOUND
            llm.callCount shouldBe 0
        }

        test("an event of a blocked origin or an inactive partner is not public and carries no fields") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val partner = fixtures.addPartner()
            transaction {
                network.lapis.cloud.server.partner.PartnerServerStore.setActive(
                    id = partner.rootId,
                    active = false,
                    now = kotlinx.datetime.LocalDateTime(2031, 1, 1, 0, 0),
                )
            }
            val outcome = service.one(fixtures.key(partner = partner))
            outcome.state shouldBe TranslationState.NOT_PUBLIC
            outcome.fields.isEmpty() shouldBe true
            llm.callCount shouldBe 0
        }

        test("hops 2: a direct partner ON THE WAY that the operator switched off blocks the event of the server behind it") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val root = fixtures.addPartner(host = "a.beispiel.de", events = listOf(PartnerEventSpec(id = "e1")))
            val behind =
                fixtures.addDiscovered(
                    root = root,
                    host = "b.beispiel.de",
                    events = listOf(PartnerEventSpec(id = "d1", title = "Dahinter")),
                )
            service.one(fixtures.key(partner = behind, eventId = "d1")).translated shouldBe true
            fixtures.setAllowed(partner = root, allowed = false)
            service.one(fixtures.key(partner = behind, eventId = "d1")).state shouldBe TranslationState.PARTNER_NOT_ALLOWED
        }

        test("hostile texts are never translated: bidi, zero width, markup, a link or a placeholder bracket in the stored text") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val partner =
                fixtures.addPartner(
                    events =
                        listOf(
                            PartnerEventSpec(id = "ok"),
                            PartnerEventSpec(id = "markup", title = "Fest <b>laut</b>"),
                            PartnerEventSpec(id = "link", title = "Siehe [hier](https://evil.example)"),
                            PartnerEventSpec(id = "token", title = "Fest ⟦L1⟧"),
                            PartnerEventSpec(id = "bidi", title = "Fest ‮abc"),
                            PartnerEventSpec(id = "zw", title = "Fest​x"),
                        ),
                )
            listOf("markup", "link", "token", "bidi", "zw").forEach {
                service.one(fixtures.key(partner = partner, eventId = it)).state shouldBe TranslationState.NOT_TRANSLATABLE
            }
            llm.callCount shouldBe 0
        }

        test(
            "a model that obeys an injection and answers with a script, an invented link or an extra key is discarded: original, 24 h negative cache",
        ) {
            val answers =
                listOf(
                    """{"title":"EN: <script>alert(1)</script>","summary":"EN: x"}""",
                    """{"title":"EN: see https://evil.example now","summary":"EN: x"}""",
                    """{"title":"EN: Sommerfest","summary":"EN: Ein Fest","description":"extra"}""",
                    """{"title":"EN: Sommerfest 22","summary":"EN: Ein Fest"}""",
                )
            for (answer in answers) {
                val llm = ScriptedLlm { LlmResult.Success(text = answer, tokensIn = 1, tokensOut = 1) }
                val service = newService(llm)
                val partner =
                    fixtures.addPartner(
                        host = "h${answers.indexOf(answer)}.beispiel.de",
                        events = listOf(PartnerEventSpec(id = "e1", title = "Sommerfest", summary = "Ein Fest")),
                    )
                val key = fixtures.key(partner = partner)
                val first = service.one(key)
                first.translated shouldBe false
                first.translationPending shouldBe true
                fixtures.cachedRowsOf(key) shouldBe 0L
                llm.callCount shouldBe 1
                // within the cooldown: no second call; ten hours later (past the ten-minute failure cooldown) still none
                service.one(key)
                clock = Instant.parse("2031-01-01T20:00:00Z")
                service.one(key)
                llm.callCount shouldBe 1
                clock = Instant.parse("2031-01-01T10:00:00Z")
            }
        }

        test("provider failure, timeout and exception give the original and pending, never an error text") {
            listOf<suspend (network.lapis.cloud.server.ai.llm.LlmRequest) -> LlmResult>(
                { failure(LlmFailureKind.TIMEOUT) },
                { failure(LlmFailureKind.UPSTREAM_ERROR) },
                { error("boom") },
            ).forEach { responder ->
                val llm = ScriptedLlm(responder)
                val service = newService(llm)
                val partner = fixtures.addPartner(host = "x${Uuid.random().toString().take(6)}.beispiel.de")
                val outcome = service.one(fixtures.key(partner = partner))
                outcome.translated shouldBe false
                outcome.translationPending shouldBe true
                outcome.fields.getValue(TranslatableField.TITLE) shouldBe "Sommerfest"
            }
        }

        test("limit per origin: the 41st job of one origin in 24 hours starts no model call") {
            val llm = ScriptedLlm()
            val budget = TranslationPartnerBudget(dailyChars = 10_000_000, maxJobsPerOrigin = 3, maxJobsPerRoot = 100) { clock }
            val service = newService(llm, partnerBudget = budget)
            val events = (1..5).map { PartnerEventSpec(id = "e$it", title = "Fest $it", summary = null) }
            val partner = fixtures.addPartner(events = events)
            val results = events.map { service.one(fixtures.key(partner = partner, eventId = it.id)) }
            results.count { it.translated } shouldBe 3
            results.count { it.translationPending } shouldBe 2
            llm.callCount shouldBe 3
            budget.exhaustedFor(originHost = partner.host, rootId = partner.rootId) shouldBe true
        }

        test("the global budget refuses a partner job: the partner budget is given back (no slot, no characters used)") {
            val llm = ScriptedLlm()
            val budget = TranslationPartnerBudget(dailyChars = 10_000_000, maxJobsPerOrigin = 1, maxJobsPerRoot = 1) { clock }
            val service = newService(llm, partnerBudget = budget, globalBudget = TranslationDailyBudget(dailyChars = 1) { clock })
            val partner = fixtures.addPartner(events = listOf(PartnerEventSpec(id = "e1", title = "Sommerfest", summary = null)))
            val outcome = service.one(fixtures.key(partner = partner, eventId = "e1"))
            outcome.translated shouldBe false
            llm.callCount shouldBe 0
            budget.exhaustedFor(originHost = partner.host, rootId = partner.rootId) shouldBe false
        }

        test("limit per root partner: two origins of one root share the root limit") {
            val llm = ScriptedLlm()
            val budget = TranslationPartnerBudget(dailyChars = 10_000_000, maxJobsPerOrigin = 100, maxJobsPerRoot = 2) { clock }
            val service = newService(llm, partnerBudget = budget)
            val root = fixtures.addPartner(host = "a.beispiel.de", events = listOf(PartnerEventSpec(id = "e1", title = "Eins")))
            val behind =
                fixtures.addDiscovered(
                    root = root,
                    host = "b.beispiel.de",
                    events = listOf(PartnerEventSpec(id = "d1", title = "Zwei"), PartnerEventSpec(id = "d2", title = "Drei")),
                )
            val a = service.one(fixtures.key(partner = root, eventId = "e1"))
            val b = service.one(fixtures.key(partner = behind, eventId = "d1"))
            val c = service.one(fixtures.key(partner = behind, eventId = "d2"))
            listOf(a, b, c).count { it.translated } shouldBe 2
            llm.callCount shouldBe 2
        }

        test("the partner share of the daily budget keeps room for the own events") {
            val llm = ScriptedLlm()
            val config = TranslateConfig.operationalForTest(dailyCharBudget = 100, waitTimeoutMs = 20_000)
            val service = newService(llm, config = config)
            val partner =
                fixtures.addPartner(
                    events =
                        listOf(
                            PartnerEventSpec(id = "e1", title = "A".repeat(40), summary = null),
                            PartnerEventSpec(id = "e2", title = "B".repeat(40), summary = null),
                        ),
                )
            service.one(fixtures.key(partner = partner, eventId = "e1")).translated shouldBe true
            // 40 + 40 chars > 50 % of 100
            service.one(fixtures.key(partner = partner, eventId = "e2")).translated shouldBe false
            llm.callCount shouldBe 1
        }

        test("one call asks the spend question at most once, and honours the number of jobs it may still start") {
            val llm = ScriptedLlm()
            val service = newService(llm)
            val events = (1..4).map { PartnerEventSpec(id = "e$it", title = "Fest $it", summary = null) }
            val partner = fixtures.addPartner(events = events)
            var asked = 0
            val batch =
                service.translatePartnerEvents(
                    keys = events.map { fixtures.key(partner = partner, eventId = it.id) },
                    target = "en",
                    maySpend = {
                        asked++
                        true
                    },
                    maxNewJobs = 3,
                )
            asked shouldBe 1
            batch.newJobsStarted shouldBe 3
            batch.outcomes.values.count { it.translated } shouldBe 3
            batch.outcomes.values.count { it.translationPending } shouldBe 1
            // a refused spend leaves everything pending without a job
            val llm2 = ScriptedLlm()
            val service2 = newService(llm2)
            val refused =
                service2.translatePartnerEvents(
                    keys =
                        listOf(
                            fixtures.key(partner = partner, eventId = "e4"),
                        ),
                    target = "en",
                    maySpend = {
                        false
                    },
                )
            refused.outcomes.values
                .single()
                .translationPending shouldBe true
            refused.newJobsStarted shouldBe 0
        }

        test("single flight: ten parallel requests for one partner event make ONE model call") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            val service = newService(llm)
            val partner = fixtures.addPartner()
            val key = fixtures.key(partner = partner)
            val scope = CoroutineScope(Dispatchers.IO)
            val calls = (1..10).map { scope.async { service.one(key) } }
            withTimeout(20_000) { entered.await() }
            release.complete(Unit)
            val results = withTimeout(30_000) { calls.awaitAll() }
            results.all { it.translated } shouldBe true
            llm.callCount shouldBe 1
        }

        test("race: the partner is switched off while the job waits for the model -- nothing is stored") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            val service = newService(llm)
            val partner = fixtures.addPartner()
            val key = fixtures.key(partner = partner)
            val scope = CoroutineScope(Dispatchers.IO)
            val call = scope.async { service.one(key) }
            withTimeout(20_000) { entered.await() }
            fixtures.setAllowed(partner = partner, allowed = false)
            release.complete(Unit)
            val outcome = withTimeout(30_000) { call.await() }
            outcome.translated shouldBe false
            fixtures.cachedRowsOf(key) shouldBe 0L
        }

        test("race: a refetch with a changed title during the job -- the stale result is not stored") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            val service = newService(llm)
            val partner = fixtures.addPartner()
            val key = fixtures.key(partner = partner)
            val scope = CoroutineScope(Dispatchers.IO)
            val call = scope.async { service.one(key) }
            withTimeout(20_000) { entered.await() }
            // the next hourly fetch brings another title for the same event id (the key stays the same)
            transaction {
                network.lapis.cloud.server.partner.PartnerServerStore.applyFetchSuccess(
                    id = partner.rootId,
                    parsed = fixtures.reparsed(partner = partner, events = listOf(PartnerEventSpec(id = "e1", title = "Winterfest"))),
                    etag = null,
                    now =
                        network.lapis.cloud.server.db.DbClock
                            .nowLocalDateTime(),
                )
            }
            release.complete(Unit)
            withTimeout(30_000) { call.await() }
            fixtures.cachedRowsOf(key) shouldBe 0L
        }

        test(
            "race: the author's consent is withdrawn by the refetch while the job runs -- nothing is stored, the rows of the event are gone",
        ) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            val service = newService(llm)
            val partner = fixtures.addPartner()
            val key = fixtures.key(partner = partner)
            val scope = CoroutineScope(Dispatchers.IO)
            val call = scope.async { service.one(key) }
            withTimeout(20_000) { entered.await() }
            transaction {
                network.lapis.cloud.server.partner.PartnerServerStore.applyFetchSuccess(
                    id = partner.rootId,
                    parsed = fixtures.reparsed(partner = partner, events = listOf(PartnerEventSpec(id = "e1", consent = false))),
                    etag = null,
                    now =
                        network.lapis.cloud.server.db.DbClock
                            .nowLocalDateTime(),
                )
            }
            release.complete(Unit)
            withTimeout(30_000) { call.await() }
            fixtures.cachedRowsOf(key) shouldBe 0L
        }

        test("the display epoch is a plain counter the switch bumps (the overview memo key)") {
            val before = PartnerDisplayEpoch.current()
            PartnerDisplayEpoch.bump()
            (PartnerDisplayEpoch.current() > before) shouldBe true
        }
    })
