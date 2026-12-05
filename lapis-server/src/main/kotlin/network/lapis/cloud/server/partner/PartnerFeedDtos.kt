package network.lapis.cloud.server.partner

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/*
 * V1.9.244 -- the wire format of the public partner feed, version 1. Used for the output (PartnerFeedBuilder) AND for the input (PartnerFeedParser).
 * Extensibility rules (docs/architecture/partner-server-feed.adoc): unknown fields are ignored; new kinds of entries are NEW named lists with a
 * `kind` per entry, never new meanings of existing fields; a breaking change is `schemaVersion` 2 under a new path.
 */

internal const val PARTNER_FEED_KIND = "lapis-partner-feed"
internal const val PARTNER_FEED_EVENT_KIND = "event"
internal const val PARTNER_FEED_PARTNER_KIND = "partner"
internal const val PARTNER_FEED_PATH = "/api/public/partner-feed/v1"

@Serializable
internal data class PartnerFeedV1(
    val schemaVersion: Int,
    val kind: String,
    val serverId: String,
    val name: String,
    val generatedAt: String,
    val events: List<PartnerFeedEvent> = emptyList(),
    val partners: List<PartnerFeedPartner> = emptyList(),
    val partnersHidden: Boolean = false,
    /** V1.9.312: this server's own public signing key (the one `/federation/actor` publishes). Additive; an older parser ignores it. Null when none exists yet. */
    val signingKey: PartnerFeedSigningKey? = null,
    /**
     * V1.9.357: this server's country code. A [JsonElement] on purpose: with `isLenient = false` a `String?` of a wrong type would reject the
     * WHOLE feed. Omitted when unknown (`explicitNulls = false`).
     */
    val country: JsonElement? = null,
)

/** [keyId] is `<actor URI>#main-key` (an https URI on the announcing host); [publicKeyPem] an X.509 RSA public key (2048..4096 bits). */
@Serializable
internal data class PartnerFeedSigningKey(
    val keyId: String,
    val publicKeyPem: String,
)

/** [startsAt] / [endsAt]: ISO-8601 WITH offset (`2026-11-05T19:00:00+01:00`); [timeZone]: IANA id of the organisation (display only). */
@Serializable
internal data class PartnerFeedEvent(
    val kind: String,
    val id: String,
    val title: String,
    val startsAt: String,
    val endsAt: String,
    val timeZone: String,
    val online: Boolean,
    val place: String? = null,
    val summary: String? = null,
    val url: String,
    val recurrence: PartnerFeedRecurrence? = null,
    /** V1.9.345: the author's consent to machine translation of title/summary. Absent (an older partner) = false = never translated. */
    val translationConsent: Boolean = false,
    /** V1.9.345: language of title/summary, one of `TranslationLanguages.SUPPORTED` (exact code); anything else counts as absent. */
    val sourceLang: String? = null,
)

@Serializable
internal data class PartnerFeedRecurrence(
    val sentence: String,
)

@Serializable
internal data class PartnerFeedPartner(
    val kind: String,
    val host: String,
    val name: String,
)

internal val PARTNER_FEED_JSON =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
        isLenient = false
    }
