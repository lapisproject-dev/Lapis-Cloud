package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.module
import network.lapis.cloud.server.security.OnlineSessionCountsSupport
import network.lapis.cloud.shared.domain.AccountRole

private const val RPC_ROUTE = "/rpc/routeOnlineCountsServiceManager0"
private const val RPC_BODY = """{"id":1,"jsonrpc":"2.0","method":"onlineCounts","params":[]}"""

/**
 * V1.9.389 (SEC-04) -- what the Kilua RPC endpoint accepts, measured on the real application (see
 * `docs/architecture/browser-request-protection.adoc`). The guard protects `/rpc` by `Origin` and `Sec-Fetch-Site`; this test also pins
 * what the endpoint does with a body that a cross-site HTML form COULD send without a preflight (`text/plain`).
 */
class KiluaRpcRequestShapeTest :
    FunSpec({
        val fixtures =
            network.lapis.cloud.server.rpc
                .MemberStatisticsFixtures()

        beforeSpec { DatabaseConfig.connect() }
        afterEach {
            OnlineSessionCountsSupport.cleanUp()
            fixtures.cleanUp()
        }

        test("the same-origin JSON call works") {
            testApplication {
                application { module() }
                val admin = fixtures.member(role = AccountRole.ADMIN)
                OnlineSessionCountsSupport.session(memberId = admin)
                val response =
                    client.post(RPC_ROUTE) {
                        header("X-Member-Id", admin.toString())
                        header("Origin", "http://localhost:8080")
                        contentType(ContentType.Application.Json)
                        setBody(RPC_BODY)
                    }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldContain "signedIn"
            }
        }

        test("a cross-origin call is refused by the guard before any service code runs") {
            testApplication {
                application { module() }
                val admin = fixtures.member(role = AccountRole.ADMIN)
                val response =
                    client.post(RPC_ROUTE) {
                        header("X-Member-Id", admin.toString())
                        header("Origin", "https://evil.example")
                        contentType(ContentType.Application.Json)
                        setBody(RPC_BODY)
                    }
                response.status shouldBe HttpStatusCode.Forbidden
                response.bodyAsText() shouldBe """{"code":"CROSS_ORIGIN_REFUSED"}"""
            }
        }

        test("measured: a text/plain body holding valid JSON, with no Origin, is refused with 415 by content negotiation") {
            testApplication {
                application { module() }
                val admin = fixtures.member(role = AccountRole.ADMIN)
                OnlineSessionCountsSupport.session(memberId = admin)
                val response =
                    client.post(RPC_ROUTE) {
                        header("X-Member-Id", admin.toString())
                        contentType(ContentType.Text.Plain)
                        setBody(RPC_BODY)
                    }
                response.status shouldBe HttpStatusCode.UnsupportedMediaType
                // never reaches the service: no figures in the answer
                response.bodyAsText().contains("signedIn") shouldBe false
            }
        }
    })
