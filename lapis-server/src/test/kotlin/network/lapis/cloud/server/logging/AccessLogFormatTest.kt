package network.lapis.cloud.server.logging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain

class AccessLogFormatTest :
    FunSpec({
        val secret = "tok_AbCdEf0123456789xyzXYZ"

        test("every token prefix is masked") {
            AccessLogFormat.TOKEN_PATH_PREFIXES.forEach { prefix ->
                AccessLogFormat.maskedPath("$prefix$secret") shouldBe "$prefix***"
                AccessLogFormat.maskedPath("$prefix$secret/more") shouldBe "$prefix***"
            }
        }

        test("case, doubled slashes, percent-encoding and dot segments cannot hide a token path") {
            listOf("/M/C/$secret", "//m/c/$secret", "/%6d/%63/$secret", "/m/./c/$secret", "/x/../m/c/$secret", "/m//c/$secret").forEach {
                AccessLogFormat.maskedPath(it) shouldNotContain secret
            }
        }

        test("the query is dropped completely") {
            AccessLogFormat.maskedPath("/veranstaltung/fest/ticket?token=$secret&code=1") shouldBe "/veranstaltung/fest/ticket"
            AccessLogFormat.maskedPath("/federation/oidc/callback?code=abc&state=def") shouldBe "/federation/oidc/callback"
        }

        test("a long opaque path segment is masked, short words and UUIDs stay") {
            AccessLogFormat.maskedPath("/public/x/$secret") shouldBe "/public/x/***"
            AccessLogFormat.maskedPath("/api/members/00000000-0000-0000-0000-000000000001/card.pdf") shouldBe
                "/api/members/00000000-0000-0000-0000-000000000001/card.pdf"
            AccessLogFormat.maskedPath("/api/auth/login") shouldBe "/api/auth/login"
        }

        test("control characters are removed and the line is bounded") {
            AccessLogFormat.maskedPath("/a\r\nFAKE 200: GET - /admin") shouldNotContain "\n"
            AccessLogFormat.maskedPath("/" + "a/".repeat(500)).length shouldBe 300
        }
    })
