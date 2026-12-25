package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.net.URI

class OriginMatchingTest :
    FunSpec({
        val canonical = URI("https://cloud.example.org")

        fun matches(claimed: String) = matchesCanonicalOrigin(claimed = claimed, canonical = canonical)

        test("exact origin, case-insensitive scheme/host and default port match") {
            matches("https://cloud.example.org") shouldBe true
            matches("HTTPS://Cloud.Example.ORG") shouldBe true
            matches("https://cloud.example.org:443") shouldBe true
            matches("https://cloud.example.org/") shouldBe true
        }

        test("a configured origin in upper case still matches") {
            matchesCanonicalOrigin(
                claimed = "https://cloud.example.org",
                canonical = parseCanonicalOrigin("HTTPS://CLOUD.example.org/")!!,
            ) shouldBe
                true
        }

        test("everything that is not exactly our origin is refused") {
            listOf(
                "null",
                "",
                "https://cloud.example.org.", // trailing dot is a different host name
                "https://cloud.example.org:8443",
                "http://cloud.example.org",
                "https://x.example.org",
                "https://evil@cloud.example.org",
                "https://cloud.example.org@evil.example",
                "https://cloud.example.org/path",
                "https://cloud.example.org?x=1",
                "https://cloud.example.org#frag",
                "ftp://cloud.example.org",
                "ht!tp://%%",
                "https://[::1]",
            ).forEach { matches(it) shouldBe false }
        }

        test("parseCanonicalOrigin accepts only a plain http(s) origin") {
            (parseCanonicalOrigin("http://localhost:8080") != null) shouldBe true
            parseCanonicalOrigin("https://cloud.example.org/app") shouldBe null
            parseCanonicalOrigin("https://u:p@cloud.example.org") shouldBe null
            parseCanonicalOrigin("not a url") shouldBe null
            parseCanonicalOrigin("ftp://x.example") shouldBe null
        }

        test("the default port of http and https is normalised on both sides") {
            matchesCanonicalOrigin(claimed = "http://localhost:80", canonical = URI("http://localhost")) shouldBe true
            matchesCanonicalOrigin(claimed = "https://localhost:80", canonical = URI("http://localhost")) shouldBe false
        }
    })
