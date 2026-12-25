package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards

private const val ORIGIN = "http://localhost:8080"
private const val PASSWORD = "a-genuinely-strong-password-1"

/**
 * V1.9.389 (SEC-04, SEC-06) -- the guard together with the real auth routes and a DB-backed write route, on H2 AND PostgreSQL.
 * Route level only (no `module()`): the Postgres lane must never boot the full application.
 */
abstract class SameOriginAuthRoutesScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = LoginProtectionFixtures()

        beforeSpec { db.activate() }
        installLaneGuards(db = db)
        afterSpec {
            try {
                fx.cleanUp()
            } finally {
                db.deactivate()
            }
        }

        fun app(block: suspend ApplicationTestBuilder.() -> Unit) =
            testApplication {
                application {
                    install(ContentNegotiation) { json() }
                    routing {
                        install(SameOriginGuard) { canonicalOrigin = parseCanonicalOrigin(ORIGIN) }
                        registerAuthRoutes(
                            rateLimiter = LoginRateLimiter(),
                            cookieSecure = false,
                            passwordResetRateLimiter = LoginRateLimiter(),
                            passwordResetMailer = LoginProtectionFixtures.NoopMailer,
                            friendEmailVerifyRateLimiter = LoginRateLimiter(),
                        )
                        // stands in for any state-changing route that acts on the session's member
                        post("/api/probe/rename") {
                            val me = resolveCurrentMember(call)
                            fx.rename(id = me.memberId, name = "RENAMED")
                            call.respondText("renamed")
                        }
                    }
                }
                block()
            }

        suspend fun ApplicationTestBuilder.login(email: String): String {
            val response =
                client.post("/api/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"$email","password":"$PASSWORD"}""")
                }
            response.status shouldBe HttpStatusCode.OK
            return Regex("lapis_session=([^;]+)").find(response.headers[HttpHeaders.SetCookie]!!)!!.groupValues[1]
        }

        test("login with text/plain is 415: no session, no cookie") {
            val id = fx.member(email = "sec06-plain@example.org", password = PASSWORD)
            app {
                val response =
                    client.post("/api/auth/login") {
                        contentType(ContentType.Text.Plain)
                        setBody("""{"email":"sec06-plain@example.org","password":"$PASSWORD"}""")
                    }
                response.status shouldBe HttpStatusCode.UnsupportedMediaType
                response.headers[HttpHeaders.SetCookie] shouldBe null
                fx.sessionCount(id) shouldBe 0L
            }
        }

        test("login from a foreign, sibling or header-declared cross-site origin is 403, and no session is created") {
            val id = fx.member(email = "sec04-login@example.org", password = PASSWORD)
            app {
                val attempts =
                    listOf(
                        HttpHeaders.Origin to "https://evil.example",
                        HttpHeaders.Origin to "http://sibling.localhost:8080",
                        HttpHeaders.Origin to "null",
                        "Sec-Fetch-Site" to "cross-site",
                        "Sec-Fetch-Site" to "same-site",
                    )
                for ((name, value) in attempts) {
                    val response =
                        client.post("/api/auth/login") {
                            contentType(ContentType.Application.Json)
                            header(name, value)
                            setBody("""{"email":"sec04-login@example.org","password":"$PASSWORD"}""")
                        }
                    response.status shouldBe HttpStatusCode.Forbidden
                    response.bodyAsText() shouldContain CROSS_ORIGIN_REFUSED_CODE
                    response.headers[HttpHeaders.SetCookie] shouldBe null
                }
                fx.sessionCount(id) shouldBe 0L
            }
        }

        test("login without Origin and Sec-Fetch-Site (the mobile app) and with the real origin both work") {
            val id = fx.member(email = "sec04-ok@example.org", password = PASSWORD)
            app {
                login("sec04-ok@example.org")
                client
                    .post("/api/auth/login") {
                        contentType(ContentType.Application.Json)
                        header(HttpHeaders.Origin, ORIGIN)
                        header("Sec-Fetch-Site", "same-origin")
                        setBody("""{"email":"sec04-ok@example.org","password":"$PASSWORD"}""")
                    }.status shouldBe HttpStatusCode.OK
                fx.sessionCount(id) shouldBe 2L
            }
        }

        test("logout: cookie without JSON is 415, Bearer-only without a content type revokes the session (mobile)") {
            val id = fx.member(email = "sec06-logout@example.org", password = PASSWORD)
            app {
                val token = login("sec06-logout@example.org")
                client
                    .post("/api/auth/logout") { header(HttpHeaders.Cookie, "lapis_session=$token") }
                    .status shouldBe HttpStatusCode.UnsupportedMediaType
                (SessionStore.resolve(token)?.memberId == id) shouldBe true
                client
                    .post("/api/auth/logout") { header(HttpHeaders.Authorization, "Bearer $token") }
                    .status shouldBe HttpStatusCode.NoContent
                SessionStore.resolve(token) shouldBe null
            }
        }

        test("password reset request and confirm: text/plain and cross-site are both refused") {
            fx.member(email = "sec06-reset@example.org", password = PASSWORD)
            app {
                for (path in listOf("/api/auth/password-reset/request", "/api/auth/password-reset/confirm")) {
                    client
                        .post(path) {
                            contentType(ContentType.Text.Plain)
                            setBody("""{"email":"sec06-reset@example.org","token":"x","newPassword":"y"}""")
                        }.status shouldBe HttpStatusCode.UnsupportedMediaType
                    client
                        .post(path) {
                            contentType(ContentType.Application.Json)
                            header(HttpHeaders.Origin, "https://evil.example")
                            setBody("""{"email":"sec06-reset@example.org","token":"x","newPassword":"y"}""")
                        }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("a state-changing route: cross-site with the victim's cookie is refused and changes nothing, same-origin goes through") {
            val id = fx.member(email = "sec04-write@example.org", password = PASSWORD, displayName = "ORIGINAL")
            app {
                val token = login("sec04-write@example.org")
                val cookie = "lapis_session=$token"
                client
                    .post("/api/probe/rename") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, "https://evil.example")
                    }.status shouldBe HttpStatusCode.Forbidden
                client
                    .post("/api/probe/rename") {
                        header(HttpHeaders.Cookie, cookie)
                        header("Sec-Fetch-Site", "cross-site")
                    }.status shouldBe HttpStatusCode.Forbidden
                fx.displayName(id) shouldBe "ORIGINAL"
                client
                    .post("/api/probe/rename") {
                        header(HttpHeaders.Cookie, cookie)
                        header(HttpHeaders.Origin, ORIGIN)
                    }.status shouldBe HttpStatusCode.OK
                fx.displayName(id) shouldBe "RENAMED"
            }
        }
    })
