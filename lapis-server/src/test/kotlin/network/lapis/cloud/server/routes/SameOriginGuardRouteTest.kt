package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.net.URI

class SameOriginVerdictTest :
    FunSpec({
        val canonical = URI("https://cloud.example.org")

        fun verdict(vararg pairs: Pair<String, String>): GuardRefusal? {
            val headers =
                Headers.build {
                    pairs.forEach { (name, value) -> append(name, value) }
                }
            return sameOriginVerdict(headers = headers, canonical = canonical)
        }

        test("a matching Origin passes, with or without Sec-Fetch-Site same-origin") {
            verdict(HttpHeaders.Origin to "https://cloud.example.org") shouldBe null
            verdict(HttpHeaders.Origin to "https://cloud.example.org", "Sec-Fetch-Site" to "same-origin") shouldBe null
        }

        test("neither header: a non-browser client, passes") {
            sameOriginVerdict(headers = Headers.Empty, canonical = canonical) shouldBe null
        }

        test("Sec-Fetch-Site other than exactly same-origin is refused, even without Origin") {
            verdict("Sec-Fetch-Site" to "cross-site") shouldBe GuardRefusal.SEC_FETCH_SITE
            verdict("Sec-Fetch-Site" to "same-site") shouldBe GuardRefusal.SEC_FETCH_SITE
            verdict("Sec-Fetch-Site" to "none") shouldBe GuardRefusal.SEC_FETCH_SITE
            verdict("Sec-Fetch-Site" to "Same-Origin") shouldBe GuardRefusal.SEC_FETCH_SITE
        }

        test("Origin: null, a foreign or a malformed Origin is refused") {
            verdict(HttpHeaders.Origin to "null") shouldBe GuardRefusal.ORIGIN_NULL
            verdict(HttpHeaders.Origin to "https://evil.example") shouldBe GuardRefusal.ORIGIN_MISMATCH
            verdict(HttpHeaders.Origin to "https://cloud.example.org.") shouldBe GuardRefusal.ORIGIN_MISMATCH
            verdict(HttpHeaders.Origin to "ht!tp://%%") shouldBe GuardRefusal.ORIGIN_MALFORMED
        }

        test("a duplicated Origin or Sec-Fetch-Site header is refused") {
            val twoOrigins =
                headersOf(HttpHeaders.Origin, listOf("https://cloud.example.org", "https://evil.example"))
            sameOriginVerdict(headers = twoOrigins, canonical = canonical) shouldBe GuardRefusal.DUPLICATE_HEADER
            val twoSites = headersOf("Sec-Fetch-Site", listOf("same-origin", "cross-site"))
            sameOriginVerdict(headers = twoSites, canonical = canonical) shouldBe GuardRefusal.DUPLICATE_HEADER
        }

        test("without a configured origin an Origin header is always refused") {
            sameOriginVerdict(headers = headersOf(HttpHeaders.Origin, "https://cloud.example.org"), canonical = null) shouldBe
                GuardRefusal.ORIGIN_MISMATCH
        }
    })

class SameOriginGuardRouteTest :
    FunSpec({
        val canonical = URI("https://cloud.example.org")
        val webhook = RouteKey(method = HttpMethod.Post, template = "/api/webhook/{provider}")

        fun guarded(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) =
            testApplication {
                application {
                    routing {
                        install(SameOriginGuard) {
                            canonicalOrigin = canonical
                            exemptions = mapOf(webhook to "test")
                        }
                        post("/api/things") { call.respondText("handled") }
                        put("/api/things/{id}") { call.respondText("handled put") }
                        delete("/rpc/x/{id?}") { call.respondText("handled delete") }
                        post("/api/webhook/{provider}") { call.respondText("handled webhook") }
                        post("/public/form") { call.respondText("handled public") }
                        get("/api/things") { call.respondText("read") }
                    }
                }
                block()
            }

        test("GET and OPTIONS are never checked") {
            guarded {
                client.get("/api/things") { header(HttpHeaders.Origin, "https://evil.example") }.bodyAsText() shouldBe "read"
                client.options("/api/things") { header(HttpHeaders.Origin, "https://evil.example") }.status shouldNotBe
                    HttpStatusCode.Forbidden
            }
        }

        test("a cross-origin write is refused with the fixed body, no-store, and the handler never runs") {
            guarded {
                val response = client.post("/api/things") { header(HttpHeaders.Origin, "https://evil.example") }
                response.status shouldBe HttpStatusCode.Forbidden
                response.bodyAsText() shouldBe """{"code":"CROSS_ORIGIN_REFUSED"}"""
                response.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                client.put("/api/things/7") { header("Sec-Fetch-Site", "cross-site") }.status shouldBe HttpStatusCode.Forbidden
                client.delete("/rpc/x/1") { header(HttpHeaders.Origin, "null") }.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("a same-origin write and a header-less write pass") {
            guarded {
                client.post("/api/things") { header(HttpHeaders.Origin, "https://cloud.example.org") }.bodyAsText() shouldBe "handled"
                client.post("/api/things").bodyAsText() shouldBe "handled"
                client.put("/api/things/7") { header(HttpHeaders.Origin, "https://cloud.example.org") }.bodyAsText() shouldBe "handled put"
            }
        }

        test("an exempted route and a route outside /api and /rpc pass even cross-origin") {
            guarded {
                client.post("/api/webhook/paypal") { header(HttpHeaders.Origin, "https://evil.example") }.bodyAsText() shouldBe
                    "handled webhook"
                client.post("/public/form") { header(HttpHeaders.Origin, "https://evil.example") }.bodyAsText() shouldBe "handled public"
            }
        }

        test("Bearer-only passes cross-origin, but Bearer plus a session cookie is checked") {
            guarded {
                client
                    .post("/api/things") {
                        header(HttpHeaders.Origin, "https://evil.example")
                        header(HttpHeaders.Authorization, "bearer abc")
                    }.bodyAsText() shouldBe "handled"
                client
                    .post("/api/things") {
                        header(HttpHeaders.Origin, "https://evil.example")
                        header(HttpHeaders.Authorization, "Bearer abc")
                        header(HttpHeaders.Cookie, "lapis_session=zzz")
                    }.status shouldBe HttpStatusCode.Forbidden
                client
                    .post("/api/things") {
                        header(HttpHeaders.Origin, "https://evil.example")
                        header(HttpHeaders.Authorization, "Basic abc")
                    }.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("routeTemplate renders constants, parameters and optional parameters") {
            testApplication {
                application {
                    routing {
                        post("/api/a/{id}/b/{opt?}") {
                            call.respondText(routeTemplate(call.route))
                        }
                    }
                }
                client.post("/api/a/1/b/2").bodyAsText() shouldBe "/api/a/{id}/b/{opt?}"
            }
        }
    })
