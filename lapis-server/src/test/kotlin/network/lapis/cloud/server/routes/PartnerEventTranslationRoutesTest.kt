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
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.branding.BrandConfig
import network.lapis.cloud.server.branding.ResolvedBranding
import network.lapis.cloud.server.embed.EmbedConfig
import network.lapis.cloud.server.embed.EmbedOriginAllowlist
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.partner.PartnerDisplayEpoch
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.translation.PartnerEventSpec
import network.lapis.cloud.server.translation.PartnerTranslationFixtures
import network.lapis.cloud.server.translation.ScriptedLlm
import network.lapis.cloud.server.translation.TranslationFixtures
import network.lapis.cloud.server.translation.TranslationIpRateLimiter
import network.lapis.cloud.server.translation.TranslationService
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.server.translation.latchedResponder
import kotlin.time.Duration.Companion.minutes

private const val ORIGIN = "https://partei.example"
private const val FEED = "/api/embed/v1/events"

/**
 * V1.9.345 (T4) -- the partner entries of the embed events feed and of the public overview after the language choice. The model is a
 * [ScriptedLlm]; nothing touches the network.
 */
class PartnerEventTranslationRoutesTest :
    FunSpec({
        val db = TestDatabase.H2
        val partners = PartnerTranslationFixtures()
        val own = TranslationFixtures()
        val services = mutableListOf<TranslationService>()
        val json = Json

        beforeSpec { db.activate() }
        beforeTest {
            partners.cleanup()
            PartnerDisplayEpoch.bump()
        }
        afterTest {
            services.forEach { it.close() }
            services.clear()
            own.cleanup()
            partners.cleanup()
        }
        afterSpec { db.deactivate() }

        fun generous() = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes)

        val embedConfig =
            EmbedConfig(
                enabled = true,
                allowlist = EmbedOriginAllowlist.parse(raw = ORIGIN, allowInsecure = false).allowlist,
                allowInsecureOrigins = false,
            )

        fun feature(
            llm: ScriptedLlm?,
            cfg: TranslateConfig = TranslateConfig.operationalForTest(waitTimeoutMs = 20_000),
            perMinute: Int = 1_000,
        ): EmbedFeedTranslation {
            val service = TranslationService(config = cfg, llm = llm).also { services += it }
            return EmbedFeedTranslation(service = service, ipLimiter = TranslationIpRateLimiter(perMinute = perMinute))
        }

        suspend fun feedApp(
            translation: EmbedFeedTranslation,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                routing {
                    registerEmbedEventsFeedRoutes(
                        config = embedConfig,
                        baseUrl = "https://lapis.example",
                        feedRateLimiter = generous(),
                        preflightRateLimiter = generous(),
                        pastFeedRateLimiter = generous(),
                        translation = translation,
                    )
                }
            }
            block()
        }

        suspend fun overviewApp(
            translation: EmbedFeedTranslation,
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                routing {
                    registerPublicEventsOverviewRoutes(
                        readRateLimiter = generous(),
                        branding = ResolvedBranding(title = BrandConfig.DEFAULT_TITLE, logoAvailable = false, logoPath = null),
                        navAvailability = PublicNavAvailabilityProvider(),
                        translation = translation,
                    )
                }
            }
            block()
        }

        suspend fun ApplicationTestBuilder.feedGet(query: String): HttpResponse =
            client.get("$FEED$query") { header(HttpHeaders.Origin, ORIGIN) }

        fun JsonObject.partnerEvents(): List<JsonObject> = getValue("partnerEvents").jsonArray.map { it.jsonObject }

        fun JsonObject.str(name: String) = this[name]?.jsonPrimitive?.content

        suspend fun ApplicationTestBuilder.overviewGet(query: String): HttpResponse =
            createClient {
                followRedirects = false
            }.get("/veranstaltungen$query")

        fun anchorOf(
            html: String,
            host: String = "a.beispiel.de",
            id: String = "e1",
        ): String =
            Regex("""<a [^>]*href="https://${Regex.escape(host)}/veranstaltung/$id"[^>]*>""").find(html)?.value
                ?: error("no link to $host/$id in the page")

        test(
            "feed: a translated partner entry carries the five language fields; only title and summary change; the rest stays as received",
        ) {
            val llm = ScriptedLlm()
            val partner = partners.addPartner()
            feedApp(feature(llm)) {
                val response = feedGet("?quelle=alle&lang=fr")
                val item =
                    json
                        .parseToJsonElement(response.bodyAsText())
                        .jsonObject
                        .partnerEvents()
                        .single()
                item.str("title") shouldBe "EN: Sommerfest"
                item.str("summary") shouldBe "EN: Ein Fest fuer alle"
                item.str("lang") shouldBe "fr"
                item.str("sourceLang") shouldBe "de"
                item.str("translated") shouldBe "true"
                item.str("machineTranslated") shouldBe "true"
                item.str("translationPending") shouldBe "false"
                item.str("locationText") shouldBe "Ort"
                item.str("originHost") shouldBe partner.host
                item.str("url") shouldBe "https://${partner.host}/veranstaltung/e1"
                response.headers.getAll(HttpHeaders.ContentLanguage)!!.single() shouldContain "fr"
                response.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("public, max-age=60")
            }
            llm.callCount shouldBe 1
            // the model got title and summary of this ONE event, nothing else
            llm.requests.single().userContent shouldNotContain "beispiel.de"
        }

        test("feed: the partner switch off gives the original with translated=false and no model call") {
            val llm = ScriptedLlm()
            val partner = partners.addPartner()
            partners.setAllowed(partner = partner, allowed = false)
            feedApp(feature(llm)) {
                val item =
                    json
                        .parseToJsonElement(feedGet("?quelle=alle&lang=fr").bodyAsText())
                        .jsonObject
                        .partnerEvents()
                        .single()
                item.str("title") shouldBe "Sommerfest"
                item.str("translated") shouldBe "false"
                item.str("translationPending") shouldBe "false"
                item.str("sourceLang") shouldBe "de"
            }
            llm.callCount shouldBe 0
        }

        test("feed: no consent, or an unknown source language, is never translated; an unknown language is left out, not guessed") {
            val llm = ScriptedLlm()
            partners.addPartner(
                events = listOf(PartnerEventSpec(id = "noconsent", consent = false), PartnerEventSpec(id = "nolang", lang = null)),
            )
            feedApp(feature(llm)) {
                val items = json.parseToJsonElement(feedGet("?quelle=alle&lang=fr").bodyAsText()).jsonObject.partnerEvents()
                items.size shouldBe 2
                items.forEach { it.str("translated") shouldBe "false" }
                items.single { it.str("url")!!.endsWith("/nolang") }.str("sourceLang") shouldBe null
                items.single { it.str("url")!!.endsWith("/nolang") }.str("lang") shouldBe null
            }
            llm.callCount shouldBe 0
        }

        test("feed: without a language choice the partner entries are byte-identical to before (no new keys)") {
            val llm = ScriptedLlm()
            partners.addPartner()
            feedApp(feature(llm = llm, cfg = TranslateConfig.disabled())) {
                val body = feedGet("?quelle=alle").bodyAsText()
                val item =
                    json
                        .parseToJsonElement(body)
                        .jsonObject
                        .partnerEvents()
                        .single()
                item.keys shouldBe
                    setOf(
                        "title",
                        "startsAt",
                        "endsAt",
                        "timezone",
                        "locationText",
                        "online",
                        "summary",
                        "url",
                        "originName",
                        "originHost",
                        "via",
                    )
                body shouldNotContain "sourceLang"
            }
        }

        test("feed: own and partner entries of ONE request share ONE spend question -- one slot of the per-IP limit pays for both") {
            val llm = ScriptedLlm()
            val ownId = own.event(title = "Eigenes Fest")
            partners.addPartner()
            feedApp(feature(llm = llm, perMinute = 1)) {
                val body = json.parseToJsonElement(feedGet("?quelle=alle&lang=fr").bodyAsText()).jsonObject
                body
                    .getValue("events")
                    .jsonArray
                    .map { it.jsonObject }
                    .any { it.str("title") == "EN: Eigenes Fest" } shouldBe true
                body.partnerEvents().single().str("translated") shouldBe "true"
            }
            llm.callCount shouldBe 2
            check(ownId.toString().isNotEmpty())
        }

        test("feed: a partner entry whose job is still running is pending and the whole answer is no-store") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            partners.addPartner()
            feedApp(feature(llm = llm, cfg = TranslateConfig.operationalForTest(waitTimeoutMs = 300))) {
                val response = feedGet("?quelle=alle&lang=fr")
                val item =
                    json
                        .parseToJsonElement(response.bodyAsText())
                        .jsonObject
                        .partnerEvents()
                        .single()
                item.str("translationPending") shouldBe "true"
                item.str("title") shouldBe "Sommerfest"
                response.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("no-store")
                release.complete(Unit)
            }
        }

        test(
            "overview: a translated partner title with the tag, the language on the link and none on the list item; the mark line stays German",
        ) {
            val llm = ScriptedLlm()
            partners.addPartner()
            overviewApp(feature(llm)) {
                val response = overviewGet("?lang=fr")
                val html = response.bodyAsText()
                html shouldContain "EN: Sommerfest"
                html shouldContain "<span class=\"mt-tag\" lang=\"fr\">Traduit par IA</span>"
                val anchor = anchorOf(html)
                anchor shouldContain "lang=\"fr\""
                anchor shouldContain "hreflang=\"de\""
                html shouldContain "Partnerserver:"
                html shouldNotContain "<li class=\"public-event public-event--partner\" lang="
                response.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("public, max-age=60")
                html shouldContain "original=1"
            }
        }

        test("overview: original=1 shows the original partner title without a model call") {
            val llm = ScriptedLlm()
            partners.addPartner()
            overviewApp(feature(llm)) {
                val html = overviewGet("?lang=fr&original=1").bodyAsText()
                html shouldContain "Sommerfest"
                html shouldNotContain "EN: Sommerfest"
                llm.callCount shouldBe 0
            }
        }

        test("overview: without a language wish nothing is translated; the link carries the announced language, none when it is unknown") {
            val llm = ScriptedLlm()
            partners.addPartner(events = listOf(PartnerEventSpec(id = "known", lang = "en"), PartnerEventSpec(id = "unknown", lang = null)))
            overviewApp(feature(llm)) {
                val html = overviewGet("").bodyAsText()
                anchorOf(html, id = "known") shouldContain "lang=\"en\""
                anchorOf(html, id = "unknown") shouldNotContain "lang="
                anchorOf(html, id = "unknown") shouldNotContain "hreflang"
                html shouldNotContain "mt-note"
            }
            llm.callCount shouldBe 0
        }

        test("overview: the switch of the partner takes effect at once, also for a page memoized a moment ago") {
            val llm = ScriptedLlm()
            val partner = partners.addPartner()
            overviewApp(feature(llm)) {
                overviewGet("?lang=fr").bodyAsText() shouldContain "EN: Sommerfest"
                partners.setAllowed(partner = partner, allowed = false)
                PartnerDisplayEpoch.bump()
                overviewGet("?lang=fr").bodyAsText() shouldNotContain "EN: Sommerfest"
            }
        }

        test("overview: a pending partner title shows the status line and is never memoized") {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val llm = ScriptedLlm(latchedResponder(entered = entered, release = release))
            partners.addPartner()
            overviewApp(feature(llm = llm)) {
                val first = overviewGet("?lang=fr")
                first.headers.getAll(HttpHeaders.CacheControl) shouldBe listOf("no-store")
                first.bodyAsText() shouldContain "role=\"status\""
                release.complete(Unit)
            }
        }
    })
