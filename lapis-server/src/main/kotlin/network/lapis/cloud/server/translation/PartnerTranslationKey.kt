package network.lapis.cloud.server.translation

import java.security.MessageDigest
import kotlin.uuid.Uuid

/**
 * V1.9.345 (T4) -- the content id of a partner event in `content_translation`. `partner_event.id` is new with every fetch (the cache rows are
 * replaced), so it cannot be the id of a cached translation. What is stable is the pair (announced server id, event id of that server); the server id
 * is bound to exactly one host (`uq_partner_server_remote_id`), so the key is scoped to the ORIGIN: another server can never produce the same key.
 */
internal object PartnerTranslationKey {
    private const val PREFIX = "lapis-partner-event-v1"
    private const val PREFIX_AUCTION = "lapis-partner-auction-v1"
    private const val UUID_BYTES = 16
    private const val VERSION_INDEX = 6
    private const val VARIANT_INDEX = 8

    /** First 16 bytes of SHA-256(`PREFIX NUL remoteServerId NUL remoteEventId`), version nibble 8 (custom), RFC 4122 variant. A NEW digest per call. */
    fun of(
        remoteServerId: Uuid,
        remoteEventId: String,
    ): Uuid = derive("$PREFIX\u0000$remoteServerId\u0000$remoteEventId")

    /**
     * V1.9.346 (T5) -- the content id of a partner auction hint: (origin host, teaser id) is exactly the unique key
     * `uq_auction_received_hint_origin_teaser`, so the ORIGIN is part of the key (two origins with the same teaser id never collide).
     */
    fun ofAuction(
        originHost: String,
        teaserId: String,
    ): Uuid = derive("$PREFIX_AUCTION\u0000$originHost\u0000$teaserId")

    private fun derive(input: String): Uuid {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).copyOf(UUID_BYTES)
        bytes[VERSION_INDEX] = ((bytes[VERSION_INDEX].toInt() and 0x0F) or 0x80).toByte()
        bytes[VARIANT_INDEX] = ((bytes[VARIANT_INDEX].toInt() and 0x3F) or 0x80).toByte()
        return Uuid.fromByteArray(bytes)
    }
}
