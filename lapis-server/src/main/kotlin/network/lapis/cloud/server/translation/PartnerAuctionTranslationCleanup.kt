package network.lapis.cloud.server.translation

import network.lapis.cloud.server.auction.federation.AuctionReceivedStore
import kotlin.uuid.Uuid

/**
 * What one write to a received hint means for its cached translations. [consentNow] = the effective consent AFTER the write; [sourceLangChanged] =
 * the announced source language is not the one the cached rows were made from.
 */
internal data class TranslationChange(
    val key: Uuid,
    val consentNow: Boolean,
    val title: String,
    val sourceLang: String?,
    val sourceLangChanged: Boolean = false,
)

/**
 * V1.9.351 (T5c) -- besides the write path of [TranslationService] the ONLY way to the `PARTNER_AUCTION` rows of `content_translation` (tripwire:
 * `PartnerAuctionTranslationTripwireTest`). Opens NO transaction of its own: every caller is already inside the one that changed the hints.
 * Lock order everywhere: `partner_server` row, then hint rows, then `content_translation`.
 */
internal object PartnerAuctionTranslationCleanup {
    /** After an apply: consent gone or language changed = every row of the key goes; otherwise only the rows of an older title. */
    fun afterApply(changes: List<TranslationChange>): Int {
        var deleted = 0
        val drop = changes.filter { !it.consentNow || it.sourceLangChanged }.map { it.key }
        if (drop.isNotEmpty()) deleted += onHintsDeleted(drop)
        changes.filter { it.consentNow && !it.sourceLangChanged }.forEach {
            deleted +=
                ContentTranslationStore.deleteStale(
                    type = TranslatableContentType.PARTNER_AUCTION,
                    id = it.key,
                    currentHashes = PartnerAuctionTranslationSource.hashes(PartnerAuctionTranslationSource.fields(it.title)),
                )
        }
        return deleted
    }

    /** Hints were removed (or lost their consent): their translations go with them. */
    fun onHintsDeleted(keys: Collection<Uuid>): Int =
        if (keys.isEmpty()) 0 else ContentTranslationStore.deleteForContents(type = TranslatableContentType.PARTNER_AUCTION, ids = keys)

    fun keysOfSource(sourcePartnerId: Uuid): List<Uuid> = AuctionReceivedStore.translationKeysOfSource(sourcePartnerId)

    /** The operator switched the partner's translation off, or deactivated the partner. The hints stay, their translations go. */
    fun deleteForSource(sourcePartnerId: Uuid): Int = onHintsDeleted(keysOfSource(sourcePartnerId))

    /** Safety net: rows whose key no hint with an effective consent of a direct origin refers to. In Kotlin, no `NOT IN` subquery. */
    fun sweepOrphans(): Int =
        ContentTranslationStore.deleteOrphansAndExpired(
            type = TranslatableContentType.PARTNER_AUCTION,
            liveIds = AuctionReceivedStore.liveTranslationKeys(),
        )
}
