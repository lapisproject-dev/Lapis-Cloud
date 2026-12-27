package network.lapis.cloud.server.federation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.shared.rpc.FederationRefusalCode

/** V1.9.403: the canonical spelling of a federation address. Pure text, no network. */
class FederationUriTest :
    FunSpec({
        fun refusal(raw: String): FederationRefusalCode? =
            (
                runCatching { FederationUri.normalize(raw = raw, allowPath = true) }.exceptionOrNull() as? UnsafeFederationUrlException
            )?.reason

        test("scheme and host are lower-cased, port 443 and the trailing slash and dot are dropped, the path keeps its case") {
            val normalized = FederationUri.normalize(raw = "  HTTPS://Partner.Example.:443/Federation/Actor/ ", allowPath = true)
            normalized.value shouldBe "https://partner.example/Federation/Actor"
            normalized.hostAscii shouldBe "partner.example"
            normalized.hostUnicode shouldBe null
        }

        test("an internationalised host is written in IDNA ASCII and keeps the Unicode name for display") {
            val normalized = FederationUri.normalize(raw = "https://bücher.example", allowPath = true)
            normalized.value shouldBe "https://xn--bcher-kva.example"
            normalized.hostUnicode shouldBe "bücher.example"
        }

        test("other schemes, ports, user information, query, fragment and IP literals are refused") {
            listOf(
                "http://partner.example",
                "https://partner.example:8443",
                "https://user@partner.example",
                "https://partner.example/a?b=1",
                "https://partner.example/a#b",
                "https://127.0.0.1",
                "https://2130706433",
                "https://[::1]",
                "https://",
                "partner.example",
            ).forEach { refusal(it) shouldBe FederationRefusalCode.UNSAFE_URL }
            refusal("https://partner.example/" + "x".repeat(2100)) shouldBe FederationRefusalCode.TOO_LONG
        }

        test("without a path only the bare origin is accepted") {
            runCatching { FederationUri.normalize(raw = "https://partner.example/x", allowPath = false) }.isFailure shouldBe true
            FederationUri.normalize(raw = "https://partner.example/", allowPath = false).value shouldBe "https://partner.example"
        }
    })
