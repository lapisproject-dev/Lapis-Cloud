package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import network.lapis.cloud.server.branding.BrandConfig
import network.lapis.cloud.server.branding.ResolvedBranding
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.translation.ScriptedLlm
import network.lapis.cloud.server.translation.TranslationFixtures
import network.lapis.cloud.server.translation.TranslationIpRateLimiter
import network.lapis.cloud.server.translation.TranslationService
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.server.translation.latchedResponder
import kotlin.time.Duration.Companion.minutes

/** V1.9.344 (T3) -- the language choice of `GET /veranstaltungen`: translated titles, marking, the original view, the cache policy and the wait cap. */
class PublicOverviewTranslationTest :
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

        fun feature(
            llm: ScriptedLlm?,
            cfg: TranslateConfig = TranslateConfig.operationalForTest(waitTimeoutMs = 20_000),
        ): EmbedFeedTranslation {
            val service = TranslationService(config = cfg, llm = llm).also { services += it }
            return EmbedFeedTranslation(service = service, ipLimiter = TranslationIpRateLimiter(perMinute = 1_000))
        }

        suspend fun app(
            translation: EmbedFeedTranslation,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                routing {
                    registerPublicEventsOverviewRoutes(
                        readRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
                        branding = ResolvedBranding(title = BrandConfig.DEFAULT_TITLE, logoAvailable = false, logoPath = null),
                        navAvailability = PublicNavAvailabilityProvider(),
                        translation = translation,
                    )
                }
            }
            block()
        }

        suspend fun ApplicationTestBuilder.get(query: String): HttpResponse =
            createClient { followRedirects = false }.get("/veranstaltungen$query")

        test("a translated own entry: translated title, tag, list note with the way to the originals, one-minute cache") {
            val llm = ScriptedLlm()
            fixtures.event(title = "Sommerfest")
            app(feature(llm)) {
                val response = get("?lang=fr")
                response.status shouldBe HttpStatusCode.OK
                val html = response.bodyAsText()
                html shouldContain "EN: Sommerfest"
                html shouldContain "<span class=\"mt-tag\" lang=\"fr\">Traduit par IA</span>"
                html shouldContain "Certaines entrées sont traduites automatiquement (IA)."
                html shouldContain "?lang=fr&amp;original=1"
                response.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("public, max-age=60")
                response.headers.getAll(HttpHeaders.Vary) shouldBe listOf("Accept-Encoding")
            }
        }

        test("without a wish, or with the switch off, the page is as before and cached for five minutes") {
            val llm = ScriptedLlm()
            fixtures.event(title = "Sommerfest")
            app(feature(llm)) {
                val plain = get("")
                plain.bodyAsText() shouldNotContain "mt-note"
                plain.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("public, max-age=300")
                fixtures.setSwitch(false)
                val off = get("?lang=fr")
                off.bodyAsText() shouldNotContain "mt-note"
                off.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("public, max-age=300")
            }
            llm.callCount shouldBe 0
        }

        test("pending: status line, no-store, never memoized (the next call after the job is translated)") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            fixtures.event(title = "Sommerfest")
            app(feature(llm, TranslateConfig.operationalForTest(waitTimeoutMs = 20_000))) {
                val started = System.nanoTime()
                val first = get("?lang=fr")
                val tookMs = (System.nanoTime() - started) / 1_000_000
                first.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("no-store")
                first.bodyAsText() shouldContain "role=\"status\""
                first.bodyAsText() shouldContain "Certaines traductions sont encore en préparation."
                // the overview waits at most 1.5 s, never the configured 20 s
                (tookMs < 10_000) shouldBe true
                release.complete(Unit)
                var tries = 0
                while (tries++ < 100 && !get("?lang=fr").bodyAsText().contains("EN: Sommerfest")) kotlinx.coroutines.delay(100)
                get("?lang=fr").bodyAsText() shouldContain "EN: Sommerfest"
            }
        }

        test("original=1: no model call, noindex, canonical without original; any other value redirects") {
            val llm = ScriptedLlm()
            fixtures.event(title = "Sommerfest")
            app(feature(llm)) {
                val html = get("?lang=fr&original=1").bodyAsText()
                html shouldContain "<meta name=\"robots\" content=\"noindex,follow\">"
                html shouldNotContain "EN: Sommerfest"
                html shouldNotContain "rel=\"canonical\" href=\"https://localhost/veranstaltungen?lang=fr&original"
                llm.callCount shouldBe 0
                val redirect = get("?lang=fr&original=0")
                redirect.status shouldBe HttpStatusCode(308, "Permanent Redirect")
                redirect.headers[HttpHeaders.Location]!! shouldNotContain "original"
                get("?lang=fr&original=1&original=1").status shouldBe HttpStatusCode(308, "Permanent Redirect")
            }
        }
    })
