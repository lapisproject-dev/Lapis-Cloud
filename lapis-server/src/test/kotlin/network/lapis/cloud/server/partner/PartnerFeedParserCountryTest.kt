package network.lapis.cloud.server.partner

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** The feed as a server BEFORE V1.9.357 decodes it: no `country`. Only the fields that matter for the compatibility check. */
@Serializable
private data class PreCountryFeed(
    val schemaVersion: Int,
    val kind: String,
    val serverId: String,
    val name: String,
    val generatedAt: String,
    val events: List<PartnerFeedEvent> = emptyList(),
    val partners: List<PartnerFeedPartner> = emptyList(),
    val partnersHidden: Boolean = false,
    val signingKey: PartnerFeedSigningKey? = null,
)

/** V1.9.357 -- the additive `country` field: only an exact selectable code is read; nothing else ever invalidates the feed. */
class PartnerFeedParserCountryTest :
    FunSpec({
        fun withCountry(rawJson: String?): ByteArray {
            val base = String(feedJson())
            return if (rawJson == null) base.toByteArray() else base.replace("\"future\"", "\"country\":$rawJson,\"future\"").toByteArray()
        }

        fun parsed(bytes: ByteArray): PartnerParseResult.Ok =
            PartnerFeedParser
                .parse(
                    bytes = bytes,
                    partnerHost = PARSER_HOST,
                    ownServerId = Uuid.parse("22222222-2222-2222-2222-222222222222"),
                    knownRemoteId = null,
                    now = PARSER_NOW,
                ).shouldBeInstanceOf<PartnerParseResult.Ok>()

        test("a selectable upper case code is read, XK included") {
            parsed(withCountry("\"DE\"")).remoteCountryCode shouldBe "DE"
            parsed(withCountry("\"XK\"")).remoteCountryCode shouldBe "XK"
        }

        test("everything else is dropped without an error and the rest of the feed stays") {
            listOf(null, "\"de\"", "\"DEU\"", "\"D1\"", "\"ZZ\"", "\"XS\"", "\" DE\"", "\"\"", "49", "true", "{}", "[\"DE\"]", "null")
                .forEach { raw ->
                    val result = parsed(withCountry(raw))
                    result.remoteCountryCode shouldBe null
                    result.events.size shouldBe 1
                    result.droppedEvents shouldBe 0
                }
        }

        test("an older server decodes a feed that carries the new field") {
            val old = PARTNER_FEED_JSON.decodeFromString(PreCountryFeed.serializer(), String(withCountry("\"DE\"")))
            old.events.size shouldBe 1
            old.name shouldBe "Partner e.V."
        }
    })
