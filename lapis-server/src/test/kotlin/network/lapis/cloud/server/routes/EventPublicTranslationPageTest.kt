package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.translation.ScriptedLlm
import network.lapis.cloud.server.translation.TranslationFixtures
import network.lapis.cloud.server.translation.TranslationIpRateLimiter
import network.lapis.cloud.server.translation.TranslationService
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.server.translation.latchedResponder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * V1.9.344 (T3) -- the language choice of `GET /veranstaltung/{slug}`: marking, original view, pending, escaping and the cases that must stay
 * byte-identical. The model is a [ScriptedLlm]; nothing touches the network.
 */
class EventPublicTranslationPageTest :
    FunSpec({
        val db = TestDatabase.H2
        val fixtures = TranslationFixtures()
        val services = mutableListOf<TranslationService>()

        beforeSpec { db.activate() }
        afterTest {
            services.forEach { it.close() }
            services.clear()
            fixtures.cleanup()
        }
        afterSpec { db.deactivate() }

        fun generous() = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes)

        fun feature(
            llm: ScriptedLlm?,
            cfg: TranslateConfig = TranslateConfig.operationalForTest(waitTimeoutMs = 20_000),
        ): EmbedFeedTranslation {
            val service = TranslationService(config = cfg, llm = llm).also { services += it }
            return EmbedFeedTranslation(service = service, ipLimiter = TranslationIpRateLimiter(perMinute = 1_000))
        }

        fun slugOf(id: Uuid): String = transaction { EventTable.selectAll().where { EventTable.id eq id }.single()[EventTable.slug] }

        suspend fun app(
            translation: EmbedFeedTranslation,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                routing {
                    registerEventPublicRoutes(
                        checkoutGateways = emptyMap(),
                        baseUrl = "https://example.org",
                        mailDispatcher =
                            MailDispatcher(
                                transport = NoOpMailTransport(),
                                scope =
                                    CoroutineScope(
                                        SupervisorJob() + Dispatchers.IO,
                                    ),
                            ),
                        branding = eventTestBranding(),
                        navAvailability = eventTestNav(),
                        embedConfig = eventTestEmbedConfigEnabled("https://partei.example"),
                        pageRateLimiter = generous(),
                        attemptRateLimiter = generous(),
                        registrationRateLimiter = generous(),
                        ticketPageRateLimiter = generous(),
                        ticketCodeFailureLimiter = LoginRateLimiter(maxFailures = 10_000),
                        icsFeedRateLimiter = generous(),
                        translation = translation,
                    )
                }
            }
            block()
        }

        suspend fun ApplicationTestBuilder.page(
            id: Uuid,
            query: String = "",
            acceptLanguage: String? = null,
        ): HttpResponse =
            client.get("/veranstaltung/${slugOf(id)}$query") {
                if (acceptLanguage != null) header(HttpHeaders.AcceptLanguage, acceptLanguage)
            }

        test("without a language wish the page is byte-identical, whatever the consent, the switch or the configuration") {
            val llm = ScriptedLlm()
            val id = fixtures.event(title = "Sommerfest")
            var baseline = ""
            app(feature(llm = null, cfg = TranslateConfig.disabled())) { baseline = page(id).bodyAsText() }
            app(feature(llm)) {
                page(id).bodyAsText() shouldBe baseline
                page(id, acceptLanguage = "fr").bodyAsText() shouldBe baseline
            }
            llm.callCount shouldBe 0
            // the switch off: ?lang=fr changes nothing but the chrome language, and nothing leaves the server
            fixtures.setSwitch(false)
            app(feature(llm)) {
                val off = page(id, query = "?lang=fr").bodyAsText()
                off shouldNotContain "mt-note"
                off shouldContain "Sommerfest"
            }
            llm.callCount shouldBe 0
        }

        test("?lang=fr with consent: marked, translated, content blocks in the asked language, original link") {
            val llm = ScriptedLlm()
            val id = fixtures.event(title = "Sommerfest")
            app(feature(llm)) {
                val response = page(id, query = "?lang=fr")
                response.status shouldBe HttpStatusCode.OK
                val html = response.bodyAsText()
                html shouldContain "<html lang=\"fr\">"
                html shouldContain "<aside class=\"mt-note\" role=\"note\" lang=\"fr\">Traduit automatiquement (IA) · "
                html shouldContain "?lang=fr&amp;original=1"
                html shouldContain "<span lang=\"de\">Deutsch</span>"
                html shouldContain "<h1 class=\"event-title\" lang=\"fr\">EN: Sommerfest</h1>"
                html shouldContain "class=\"event-description\" lang=\"fr\""
                html shouldContain "<title>EN: Sommerfest"
                (html.indexOf("mt-note") < html.indexOf("event-title")) shouldBe true
                response.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("no-store")
                llm.callCount shouldBe 1
            }
        }

        test("original=1: no model call, noindex, canonical without original, way back offered, share and OG kept") {
            val llm = ScriptedLlm()
            val id = fixtures.event(title = "Sommerfest")
            app(feature(llm)) {
                val html = page(id, query = "?lang=fr&original=1").bodyAsText()
                html shouldContain "Texte original · <a href="
                html shouldContain "Afficher la traduction"
                html shouldContain "<meta name=\"robots\" content=\"noindex\">"
                html shouldNotContain "nofollow"
                html shouldContain "Sommerfest"
                html shouldNotContain "EN: Sommerfest"
                html shouldNotContain "rel=\"canonical\" href=\"https://example.org/veranstaltung/${slugOf(id)}?lang=fr&original"
                html shouldNotContain "hreflang=\"fr\" href=\"https://example.org/veranstaltung/${slugOf(id)}?lang=fr&original"
                llm.callCount shouldBe 0
                // other shapes of original are ignored: the translation is delivered
                page(id, query = "?lang=fr&original=2").bodyAsText() shouldContain "mt-note"
            }
        }

        test("an invalid, upper-case or repeated lang gives the original without a model call; Accept-Language is never read") {
            val llm = ScriptedLlm()
            val id = fixtures.event(title = "Sommerfest")
            app(feature(llm)) {
                for (query in listOf("?lang=xx", "?lang=FR", "?lang=fr&lang=en", "?lang=", "")) {
                    val html = page(id, query = query, acceptLanguage = "fr").bodyAsText()
                    html shouldNotContain "mt-note"
                    html shouldContain "Sommerfest"
                }
            }
            llm.callCount shouldBe 0
        }

        test("translated text is escaped, never interpreted") {
            val llm =
                ScriptedLlm { request ->
                    network.lapis.cloud.server.ai.llm.LlmResult.Success(
                        text =
                            kotlinx.serialization.json
                                .buildJsonObject {
                                    kotlinx.serialization.json.Json
                                        .parseToJsonElement(request.userContent)
                                        .let { it as kotlinx.serialization.json.JsonObject }
                                        .keys
                                        .forEach { key ->
                                            put(
                                                key,
                                                kotlinx.serialization.json.JsonPrimitive(
                                                    "<script>alert(1)</script> \"><img src=x onerror=alert(2)>",
                                                ),
                                            )
                                        }
                                }.toString(),
                        tokensIn = 1,
                        tokensOut = 1,
                    )
                }
            val id = fixtures.event()
            app(feature(llm)) {
                val html = page(id, query = "?lang=fr").bodyAsText()
                html shouldNotContain "<script>alert(1)"
                html shouldNotContain "<img src=x"
            }
        }

        test("pending: original with a status line, no translated marking, no-store") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            val id = fixtures.event(title = "Sommerfest")
            app(feature(llm, TranslateConfig.operationalForTest(waitTimeoutMs = 300))) {
                val response = page(id, query = "?lang=fr")
                val html = response.bodyAsText()
                html shouldContain "role=\"status\""
                html shouldContain "La traduction est en cours de préparation."
                html shouldNotContain "Traduit automatiquement"
                html shouldContain "<h1 class=\"event-title\" lang=\"de\">Sommerfest</h1>"
                response.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("no-store")
                release.complete(Unit)
            }
        }

        test("EMBED mode never translates; a failing model gives the original page with status 200") {
            val llm = ScriptedLlm()
            val id = fixtures.event(title = "Sommerfest")
            app(feature(llm)) {
                page(id, query = "?embed=1&lang=fr").bodyAsText() shouldNotContain "mt-note"
            }
            llm.callCount shouldBe 0
            val failing = ScriptedLlm { throw IllegalStateException("boom") }
            app(feature(failing)) {
                val response = page(id, query = "?lang=fr")
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldContain "Sommerfest"
            }
        }
    })
