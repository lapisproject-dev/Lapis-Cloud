package network.lapis.cloud.server.auction.federation.feed

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.auction.federation.AuctionOriginSignatures
import network.lapis.cloud.server.auction.federation.pull.AUCTION_PULL_NOW_INSTANT
import network.lapis.cloud.server.auction.federation.pull.AUCTION_PULL_OWN_HOST
import network.lapis.cloud.server.auction.federation.pull.AuctionFeedParse
import network.lapis.cloud.server.auction.federation.pull.AuctionOriginServer
import network.lapis.cloud.server.auction.federation.pull.AuctionTeaserFeedReader
import network.lapis.cloud.server.auction.federation.pull.auctionFeedBytes
import network.lapis.cloud.server.auction.federation.pull.hexId
import network.lapis.cloud.server.auction.federation.pull.parseAuctionOk
import network.lapis.cloud.shared.domain.AuctionReceivedRejectReason
import network.lapis.cloud.shared.domain.AuctionTeaser
import network.lapis.cloud.shared.domain.AuctionTeaserPriceKind
import network.lapis.cloud.shared.domain.CarpoolPullErrorCode
import kotlin.time.Instant

/**
 * V1.9.351 (T5c) -- the two versions of the auction feed contract: negotiation, the version 1 body byte for byte as before, an old reader against a
 * new sender, a new reader against an old one, and the strictness of the version 2 fields.
 */
class AuctionFeedVersionCompatTest :
    FunSpec({
        val a = AuctionOriginServer(host = "a.beispiel.de")
        val o = AuctionOriginServer(host = "o.beispiel.de")

        fun versioned(
            version: Int,
            vararg items: AuctionTeaserFeedItem,
        ): ByteArray =
            AUCTION_TEASER_FEED_JSON
                .encodeToString(
                    AuctionTeaserFeedV1.serializer(),
                    AuctionTeaserFeedV1(schemaVersion = version, complete = true, items = items.toList()),
                ).toByteArray(Charsets.UTF_8)

        fun parse(
            bytes: ByteArray,
            requestedMax: Int = AuctionTeaserFeedVersions.CURRENT,
        ) = AuctionTeaserFeedReader.parse(
            bytes = bytes,
            sourceHost = "a.beispiel.de",
            ownHost = AUCTION_PULL_OWN_HOST,
            ownHopLimit = 2,
            now = AUCTION_PULL_NOW_INSTANT,
            blockPatterns = emptyList(),
            requestedMax = requestedMax,
        )

        fun ok(bytes: ByteArray) = parse(bytes).shouldBeInstanceOf<AuctionFeedParse.Ok>().feed

        test("negotiate: only one to three ASCII digits count, the result is between 1 and the current version") {
            listOf(null, "", "abc", "0", "-1", "1 ", " 2", "9999", "2.0", "\u0662").forEach {
                AuctionTeaserFeedVersions.negotiate(it) shouldBe 1
            }
            AuctionTeaserFeedVersions.negotiate("1") shouldBe 1
            AuctionTeaserFeedVersions.negotiate("2") shouldBe 2
            AuctionTeaserFeedVersions.negotiate("3") shouldBe 2
            AuctionTeaserFeedVersions.negotiate("999") shouldBe 2
        }

        test("golden: the version 1 body is byte for byte what it was before version 2 existed") {
            val teaser =
                AuctionTeaser(
                    teaserId = "a".repeat(64),
                    revision = 5,
                    title = "Fahrrad",
                    currency = "EUR",
                    priceKind = AuctionTeaserPriceKind.CURRENT,
                    priceMinor = 2500,
                    buyNowMinor = null,
                    offersPossible = false,
                    endsAt = Instant.parse("2026-11-26T10:00:00Z"),
                    priceAsOf = Instant.parse("2026-11-24T10:00:00Z"),
                )
            val item = AuctionTeaserFeedItem(originHost = "a.beispiel.de", hops = 0, maxHops = 2, teaser = teaser, originSignature = "QUJD")
            String(versioned(version = 1, item), Charsets.UTF_8) shouldBe
                "{\"schemaVersion\":1,\"kind\":\"lapis-auction-teaser-feed\",\"complete\":true," +
                "\"items\":[{\"originHost\":\"a.beispiel.de\"," +
                "\"hops\":0,\"maxHops\":2,\"teaser\":{\"teaserId\":\"${"a".repeat(64)}\",\"revision\":5,\"title\":\"Fahrrad\"," +
                "\"currency\":\"EUR\",\"priceKind\":\"CURRENT\",\"priceMinor\":2500,\"offersPossible\":false," +
                "\"endsAt\":\"2026-11-26T10:00:00Z\",\"priceAsOf\":\"2026-11-24T10:00:00Z\"},\"via\":[],\"originSignature\":\"QUJD\"}]," +
                "\"withdrawn\":[]}"
        }

        test("an old receiver (version 1 key sets, schema 1 only) accepts every item of a new sender's version 1 answer") {
            val root = Json.parseToJsonElement(String(versioned(version = 1, a.item(seed = "1")), Charsets.UTF_8)).jsonObject
            val oldKeys = setOf("originHost", "hops", "maxHops", "teaser", "via", "originSignature")
            root.getValue("items").jsonArray.forEach { (it.jsonObject.keys - oldKeys) shouldBe emptySet() }
            parse(versioned(version = 1, a.item(seed = "1")), requestedMax = 1)
                .shouldBeInstanceOf<AuctionFeedParse.Ok>()
                .feed.items shouldHaveSize 1
        }

        test("a new receiver reads an old sender's feed; every consent is false") {
            val feed = ok(auctionFeedBytes(items = listOf(a.item(seed = "1"))))
            feed.items.single().translationConsent shouldBe false
            feed.items.single().sourceLang shouldBe null
        }

        test("version 2: consent and language are taken from a direct origin; an unknown but well formed code is kept as it is") {
            val feed =
                ok(
                    versioned(
                        2,
                        a.item(seed = "1").copy(translationConsent = true, sourceLang = "de"),
                        a.item(seed = "2").copy(translationConsent = true, sourceLang = "xx"),
                        a.item(seed = "3"),
                    ),
                )
            feed.rejected shouldBe 0
            feed.items.map { it.translationConsent } shouldBe listOf(true, true, false)
            feed.items.map { it.sourceLang } shouldBe listOf("de", "xx", null)
        }

        test(
            "a newer schema than requested is SCHEMA; version 2 keys in a version 1 feed and unknown keys in version 2 are UNKNOWN_FIELD",
        ) {
            parse(versioned(3, a.item(seed = "1"))).shouldBeInstanceOf<AuctionFeedParse.Invalid>().code shouldBe CarpoolPullErrorCode.SCHEMA
            parse(versioned(2, a.item(seed = "1")), requestedMax = 1)
                .shouldBeInstanceOf<AuctionFeedParse.Invalid>()
                .code shouldBe CarpoolPullErrorCode.SCHEMA
            val withFields = a.item(seed = "1").copy(translationConsent = true, sourceLang = "de")
            ok(versioned(1, withFields)).rejectedByReason[AuctionReceivedRejectReason.UNKNOWN_FIELD] shouldBe 1
            val third = String(versioned(2, withFields), Charsets.UTF_8).replace("\"sourceLang\":", "\"extra\":1,\"sourceLang\":")
            ok(third.toByteArray()).rejectedByReason[AuctionReceivedRejectReason.UNKNOWN_FIELD] shouldBe 1
        }

        test("wrong types, a malformed language and fields on a relayed item are FORMAT") {
            val good = String(versioned(2, a.item(seed = "1").copy(translationConsent = true, sourceLang = "de")), Charsets.UTF_8)
            listOf(
                good.replace("\"translationConsent\":true", "\"translationConsent\":\"true\""),
                good.replace("\"translationConsent\":true", "\"translationConsent\":1"),
                good.replace("\"translationConsent\":true", "\"translationConsent\":null"),
                good.replace("\"sourceLang\":\"de\"", "\"sourceLang\":5"),
                good.replace("\"sourceLang\":\"de\"", "\"sourceLang\":\"DE\""),
                good.replace("\"sourceLang\":\"de\"", "\"sourceLang\":\"deutsch\""),
                good.replace("\"sourceLang\":\"de\"", "\"sourceLang\":\"" + "a".repeat(500) + "\""),
            ).forEach {
                val feed = ok(it.toByteArray())
                feed.items shouldHaveSize 0
                feed.rejectedByReason[AuctionReceivedRejectReason.FORMAT] shouldBe 1
            }
            val relayed = o.item(seed = "2", hops = 1, via = listOf("a.beispiel.de"))
            listOf(relayed.copy(translationConsent = true), relayed.copy(sourceLang = "de")).forEach {
                ok(versioned(2, it)).rejectedByReason[AuctionReceivedRejectReason.FORMAT] shouldBe 1
            }
            ok(versioned(2, relayed)).items shouldHaveSize 1
        }

        test("the consent is not part of the origin signature: statement and verification are identical with and without it") {
            val plain = a.item(seed = "1")
            val marked = plain.copy(translationConsent = true, sourceLang = "de")
            marked.originSignature shouldBe plain.originSignature
            AuctionOriginSignatures.verify(
                teaser = marked.teaser,
                originHost = marked.originHost,
                maxHops = marked.maxHops,
                signatureB64 = marked.originSignature,
                publicKeyPem = a.keyPair.publicKeyPem,
            ) shouldBe true
            AuctionOriginSignatures.verify(
                teaser = marked.teaser.copy(title = "anders"),
                originHost = marked.originHost,
                maxHops = marked.maxHops,
                signatureB64 = marked.originSignature,
                publicKeyPem = a.keyPair.publicKeyPem,
            ) shouldBe false
            parseAuctionOk(bytes = versioned(2, marked), sourceHost = "a.beispiel.de")
                .items
                .single()
                .teaser.teaserId shouldBe hexId("1")
        }
    })
