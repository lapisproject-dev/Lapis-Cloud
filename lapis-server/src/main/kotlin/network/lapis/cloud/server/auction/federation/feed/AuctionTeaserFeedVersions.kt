package network.lapis.cloud.server.auction.federation.feed

/**
 * V1.9.351 (T5c) -- the version negotiation of the auction teaser feed. SAME path and SAME signature: the receiver announces the highest version it
 * reads in [REQUEST_HEADER], the sender answers with `min(announced, CURRENT)` and names it in [RESPONSE_HEADER] and in `schemaVersion`.
 *
 * The request header is deliberately NOT part of the signed headers: removing it only falls back to version 1 (no consent, no translation), the safe
 * direction, and changing it needs a broken TLS connection anyway. A receiver that does not send it gets the version 1 body byte for byte.
 */
internal object AuctionTeaserFeedVersions {
    const val CURRENT = 2
    const val REQUEST_HEADER = "Lapis-Auction-Feed-Max-Version"
    const val RESPONSE_HEADER = "Lapis-Auction-Feed-Version"
    private const val MAX_HEADER_LENGTH = 3

    /** Strict: one to three ASCII digits, else version 1. Never below 1, never above [CURRENT]. */
    fun negotiate(header: String?): Int {
        if (header == null || header.length !in 1..MAX_HEADER_LENGTH || !header.all { it in '0'..'9' }) return 1
        return header.toInt().coerceIn(1, CURRENT)
    }
}

/**
 * What the sender may announce about the translation of its OWN hints (version 2 only): [sourceLang] is the content language of this instance,
 * [enabled] the effective auction translation switch (main AND auction). Loaded in the transaction that builds the feed.
 */
internal class AuctionFeedTranslationAnnouncement(
    val sourceLang: String?,
    val enabled: Boolean,
)
