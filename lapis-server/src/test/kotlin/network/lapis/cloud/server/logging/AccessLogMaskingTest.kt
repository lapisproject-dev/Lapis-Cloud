package network.lapis.cloud.server.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.module
import org.slf4j.LoggerFactory

private const val SECRET = "TokSecretAbCdEf0123456789xyz"

/** V1.9.389 (SEC-10) -- no token, in the path or the query, reaches the access log: on a small app with the real format and on the full application. */
class AccessLogMaskingTest :
    FunSpec({
        fun capture(block: suspend () -> Unit): List<String> {
            val logger = LoggerFactory.getLogger("network.lapis.cloud.server.AccessLog") as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val previous = logger.level
            logger.level = Level.INFO
            logger.addAppender(appender)
            try {
                kotlinx.coroutines.runBlocking { block() }
            } finally {
                logger.detachAppender(appender)
                logger.level = previous
            }
            return appender.list.map { it.formattedMessage }
        }

        test("token path segments and every query string stay out of the log") {
            val lines =
                capture {
                    testApplication {
                        application {
                            install(CallLogging) {
                                logger = LoggerFactory.getLogger("network.lapis.cloud.server.AccessLog")
                                format { call -> AccessLogFormat.line(call) }
                            }
                            routing {
                                get("/m/c/{token}") { call.respondText("c") }
                                get("/m/o/{token}") { call.respondText("o") }
                                get("/public/member-photos/{token}") { call.respondText("p") }
                                get("/veranstaltung/{slug}/ticket") { call.respondText("t") }
                                get("/federation/oidc/callback") { call.respondText("cb") }
                            }
                        }
                        client.get("/m/c/$SECRET")
                        client.get("/m/o/$SECRET")
                        client.get("/public/member-photos/$SECRET")
                        client.get("/veranstaltung/fest/ticket?token=$SECRET")
                        client.get("/federation/oidc/callback?code=$SECRET&state=$SECRET")
                        client.get("/M/C/$SECRET")
                    }
                }
            lines.shouldNotBeEmpty()
            lines.forEach { it shouldNotContain SECRET }
            lines.any { it.startsWith("200: GET - /m/c/*** in ") } shouldBe true
        }

        test("the full application installs the masked format: a token in a query of a real route is not logged") {
            val lines =
                capture {
                    testApplication {
                        application { module() }
                        client.get("/api/ping?token=$SECRET")
                        client.post("/api/auth/login?code=$SECRET")
                        client.get("/m/c/$SECRET")
                    }
                }
            lines.shouldNotBeEmpty()
            lines.forEach { it shouldNotContain SECRET }
            lines.any { it.contains("/api/ping") } shouldBe true
        }
    })
