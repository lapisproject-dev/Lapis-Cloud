package network.lapis.cloud.server.security

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.module

class SecurityHeadersTest :
    FunSpec({
        fun withApp(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) =
            testApplication {
                application {
                    install(LapisSecurityHeaders)
                    routing {
                        get("/plain") { call.respondText("x") }
                        get("/shell") {
                            call.applyShellSecurityHeaders(
                                ShellCsp.build(
                                    livekitUrl = "wss://lk.example.org",
                                    scriptHashes = listOf("'sha256-abc'"),
                                    enforceFull = false,
                                ),
                            )
                            call.respondText("<html></html>")
                        }
                        get("/shell-enforced") {
                            call.applyShellSecurityHeaders(
                                ShellCsp.build(livekitUrl = null, scriptHashes = emptyList(), enforceFull = true),
                            )
                            call.respondText("<html></html>")
                        }
                        get("/own") {
                            call.response.header("Referrer-Policy", "no-referrer")
                            call.response.header("Content-Security-Policy", "default-src 'none'")
                            call.respondText("own")
                        }
                    }
                }
                block()
            }

        fun HttpResponse.all(name: String) = headers.getAll(name).orEmpty()

        test("every response gets nosniff and the default referrer policy") {
            withApp {
                val response = client.get("/plain")
                response.all("X-Content-Type-Options") shouldBe listOf("nosniff")
                response.all("Referrer-Policy") shouldBe listOf("strict-origin-when-cross-origin")
                client.get("/does-not-exist").all("X-Content-Type-Options") shouldBe listOf("nosniff")
            }
        }

        test("HSTS only over https, without includeSubDomains or preload") {
            withApp {
                client.get("/plain").all("Strict-Transport-Security") shouldBe emptyList()
                val https = client.get("/plain") { header("X-Forwarded-Proto", "https") }
                // without the XForwardedHeaders plugin the test app is plain http: the header must stay absent
                https.all("Strict-Transport-Security") shouldBe emptyList()
            }
            testApplication {
                application {
                    install(io.ktor.server.plugins.forwardedheaders.XForwardedHeaders) { useLastProxy() }
                    install(LapisSecurityHeaders)
                    routing { get("/plain") { call.respondText("x") } }
                }
                val hsts = client.get("/plain") { header("X-Forwarded-Proto", "https") }.all("Strict-Transport-Security")
                hsts shouldBe listOf("max-age=31536000")
                client.get("/plain").all("Strict-Transport-Security") shouldBe emptyList()
            }
        }

        test("values a route sets itself are kept and never duplicated") {
            withApp {
                val response = client.get("/own")
                response.all("Referrer-Policy") shouldBe listOf("no-referrer")
                response.all("Content-Security-Policy") shouldBe listOf("default-src 'none'")
            }
        }

        test("the shell: safe directives enforced, full policy report-only, framing denied") {
            withApp {
                val response = client.get("/shell")
                response.all("Content-Security-Policy") shouldBe listOf("frame-ancestors 'none'; base-uri 'none'; object-src 'none'")
                response.all("Content-Security-Policy-Report-Only").single() shouldContain
                    "script-src 'self' 'wasm-unsafe-eval' 'sha256-abc'"
                response.all("X-Frame-Options") shouldBe listOf("DENY")
            }
        }

        test("the shell with enforcement on sends the full policy as the enforced one") {
            withApp {
                val response = client.get("/shell-enforced")
                response.all("Content-Security-Policy").single() shouldContain "default-src 'self'"
                response.all("Content-Security-Policy-Report-Only") shouldBe emptyList()
            }
        }

        test("the real application: JSON route, 404, auth page and /pruefung keep their own values; no X-Frame-Options outside the shell") {
            testApplication {
                application { module() }
                val ping = client.get("/api/ping")
                ping.all("X-Content-Type-Options") shouldBe listOf("nosniff")
                ping.all("Referrer-Policy") shouldBe listOf("strict-origin-when-cross-origin")
                ping.all("X-Frame-Options") shouldBe emptyList()
                client.get("/definitely-not-a-route").all("X-Content-Type-Options") shouldBe listOf("nosniff")
                // an own value is not doubled: /pruefung sets no-referrer itself (404 without a client build still goes through the route)
                val review = client.get("/pruefung")
                review.all("Referrer-Policy").size shouldBe 1
                if (review.status.value == 200) {
                    review.all("Referrer-Policy") shouldBe listOf("no-referrer")
                    review.all("Content-Security-Policy").single() shouldContain "frame-ancestors 'none'"
                    review.all("X-Frame-Options") shouldBe listOf("DENY")
                }
                client.get("/app").let { if (it.status.value == 200) it.all("Content-Security-Policy-Report-Only").size shouldBe 1 }
                // the header names carry no duplicate even on a SSE-style streaming route registration
                client
                    .get("/api/ping")
                    .headers
                    .names()
                    .count { it.equals(HttpHeaders.ContentType, ignoreCase = true) } shouldBe 1
            }
        }
    })
