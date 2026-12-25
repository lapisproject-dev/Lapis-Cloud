package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import network.lapis.cloud.server.security.BcryptGate
import network.lapis.cloud.server.security.LoginEmailThrottle
import network.lapis.cloud.server.security.LoginRateLimiter
import network.lapis.cloud.server.security.PasswordHasher
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

private const val PASSWORD = "a-genuinely-strong-password-1"

/**
 * V1.9.389 (SEC-05) -- the login limiter against real account rows on H2 AND PostgreSQL: the bcrypt comparisons are counted through the
 * `passwordVerifier` seam, so a race that lets requests past the limiter would show up as a higher count.
 */
abstract class LoginRateLimitScenarios(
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

        fun app(
            verifier: (String, String?) -> Boolean = { raw, stored -> PasswordHasher.verify(rawPassword = raw, storedHash = stored) },
            gate: BcryptGate = BcryptGate(),
            ipLimiter: LoginRateLimiter = LoginRateLimiter(),
            throttle: LoginEmailThrottle = LoginEmailThrottle(),
            block: suspend ApplicationTestBuilder.() -> Unit,
        ) = testApplication {
            application {
                install(ContentNegotiation) { json() }
                install(XForwardedHeaders)
                routing {
                    registerAuthRoutes(
                        rateLimiter = ipLimiter,
                        cookieSecure = false,
                        passwordResetRateLimiter = LoginRateLimiter(),
                        passwordResetMailer = LoginProtectionFixtures.NoopMailer,
                        friendEmailVerifyRateLimiter = LoginRateLimiter(),
                        emailThrottle = throttle,
                        bcryptGate = gate,
                        passwordVerifier = verifier,
                    )
                }
            }
            block()
        }

        suspend fun ApplicationTestBuilder.attempt(
            email: String,
            password: String,
            ip: String? = null,
        ) = client
            .post("/api/auth/login") {
                contentType(ContentType.Application.Json)
                ip?.let { header("X-Forwarded-For", it) }
                setBody("""{"email":"$email","password":"$password"}""")
            }.status

        test("20 parallel wrong logins for one email from one IP: at most 5 bcrypt comparisons, the rest 429") {
            fx.member(email = "sec05-race@example.org", password = PASSWORD)
            val count = AtomicInteger()
            app(verifier = { raw, stored ->
                count.incrementAndGet()
                PasswordHasher.verify(rawPassword = raw, storedHash = stored)
            }) {
                val statuses =
                    coroutineScope {
                        (1..20)
                            .map {
                                async(
                                    Dispatchers.Default,
                                ) { attempt("sec05-race@example.org", "wrong-$it", "198.51.100.7") }
                            }.awaitAll()
                    }
                (count.get() <= 5) shouldBe true
                statuses.count { it == HttpStatusCode.Unauthorized } shouldBe count.get()
                statuses.count { it == HttpStatusCode.TooManyRequests } shouldBe 20 - count.get()
            }
        }

        test("parallel attempts from many IPs on one email stay inside the bucket") {
            fx.member(email = "sec05-many@example.org", password = PASSWORD)
            val count = AtomicInteger()
            app(verifier = { raw, stored ->
                count.incrementAndGet()
                PasswordHasher.verify(rawPassword = raw, storedHash = stored)
            }) {
                coroutineScope {
                    (1..20)
                        .map {
                            async(
                                Dispatchers.Default,
                            ) { attempt("sec05-many@example.org", "wrong-$it", "198.51.100.$it") }
                        }.awaitAll()
                }
                (count.get() <= 5) shouldBe true
            }
        }

        test("a success gives back only its own ip slot -- it cannot be used to wipe the failures counted before it") {
            fx.member(email = "sec05-own@example.org", password = PASSWORD)
            fx.member(email = "sec05-victim@example.org", password = PASSWORD)
            app {
                val ip = "203.0.113.9"
                // spray: four wrong guesses, then a correct login of the attacker's own account
                repeat(4) { attempt("sec05-victim@example.org", "guess-$it", ip) shouldBe HttpStatusCode.Unauthorized }
                attempt("sec05-own@example.org", PASSWORD, ip) shouldBe HttpStatusCode.OK
                // a reset would now allow five more guesses; with a release exactly one is left
                attempt("sec05-victim@example.org", "guess-5", ip) shouldBe HttpStatusCode.Unauthorized
                attempt("sec05-victim@example.org", "guess-6", ip) shouldBe HttpStatusCode.TooManyRequests
            }
        }

        test("a success releases its own slot and refills the account bucket") {
            fx.member(email = "sec05-good@example.org", password = PASSWORD)
            app {
                val ip = "203.0.113.50"
                repeat(10) { attempt("sec05-good@example.org", PASSWORD, ip) shouldBe HttpStatusCode.OK }
            }
        }

        test("gate saturated: 503 with Retry-After, and both reservations are given back") {
            fx.member(email = "sec05-busy@example.org", password = PASSWORD)
            val ipLimiter = LoginRateLimiter()
            val throttle = LoginEmailThrottle()
            val gate = BcryptGate(permits = 1, acquireTimeout = 50.milliseconds)
            val release = java.util.concurrent.CountDownLatch(1)
            val entered = java.util.concurrent.CountDownLatch(1)
            val slow: (String, String?) -> Boolean = { raw, stored ->
                if (raw == "slow") {
                    entered.countDown()
                    release.await()
                }
                PasswordHasher.verify(rawPassword = raw, storedHash = stored)
            }
            app(verifier = slow, gate = gate, ipLimiter = ipLimiter, throttle = throttle) {
                coroutineScope {
                    val holder = async(Dispatchers.Default) { attempt("sec05-busy@example.org", "slow", "192.0.2.1") }
                    entered.await()
                    val response =
                        client.post("/api/auth/login") {
                            contentType(ContentType.Application.Json)
                            header("X-Forwarded-For", "192.0.2.2")
                            setBody("""{"email":"sec05-busy@example.org","password":"$PASSWORD"}""")
                        }
                    response.status shouldBe HttpStatusCode.ServiceUnavailable
                    (response.headers[HttpHeaders.RetryAfter] != null) shouldBe true
                    release.countDown()
                    holder.await()
                }
                // the refused request did not use up its reservations: the full budget is still there for that IP and email
                repeat(3) { attempt("sec05-busy@example.org", "wrong-$it", "192.0.2.2") shouldBe HttpStatusCode.Unauthorized }
            }
        }
    })
