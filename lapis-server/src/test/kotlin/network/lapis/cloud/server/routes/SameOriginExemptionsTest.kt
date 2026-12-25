package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.module

/**
 * V1.9.389 -- every exemption of [SameOriginExemptions] is tested one by one on the real application: a cross-origin call WITH a victim
 * cookie gets past the guard (no `CROSS_ORIGIN_REFUSED`) -- and the route then answers on its own terms (signature missing, CORS
 * allowlist, ...), never as the cookie's member.
 */
class SameOriginExemptionsTest :
    FunSpec({
        val exemptRoutes =
            mapOf(
                "/api/webhooks/paypal" to "{}",
                "/api/webhooks/stripe" to "{}",
                "/api/embed/v1/donation/checkout" to "{}",
                "/api/embed/v1/event/some-event/registration" to "{}",
            )

        exemptRoutes.forEach { (path, body) ->
            test("$path: a cross-origin call with a session cookie is not stopped by the guard") {
                testApplication {
                    application { module() }
                    val response =
                        client.post(path) {
                            header("Origin", "https://partner.example")
                            header("Sec-Fetch-Site", "cross-site")
                            header("Cookie", "lapis_session=a-victim-session")
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    response.bodyAsText() shouldNotContain CROSS_ORIGIN_REFUSED_CODE
                    // the route answered itself (client error, not found or unavailable) -- it never acted as a signed-in member
                    (response.status.value in 400..599) shouldBe true
                }
            }
        }

        test("the same four routes are the whole exemption list") {
            SameOriginExemptions.ALL.keys
                .map { it.template }
                .toSet() shouldBe
                setOf(
                    "/api/webhooks/paypal",
                    "/api/webhooks/stripe",
                    "/api/embed/v1/donation/checkout",
                    "/api/embed/v1/event/{slug}/registration",
                )
        }
    })
