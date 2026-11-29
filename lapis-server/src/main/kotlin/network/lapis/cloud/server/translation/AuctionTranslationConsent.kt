package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.db.generated.AuctionTable
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/**
 * V1.9.348 (T5b) -- the ONLY writer of `auction.translation_consent` / `_by` / `_at` (tripwire: `TranslationStructureTest`).
 *
 * `_by`/`_at` hold the LAST decision (grant or revoke; the CHECK `chk_auction_translation_consent` needs both while the consent is on) and are the
 * "generation" a running job compares against when it stores its result: a revoke followed by a re-grant always produces a strictly later `_at`.
 */
internal object AuctionTranslationConsent {
    /**
     * Runs in the caller's transaction, with the auction row ALREADY locked by the caller. Sets value, decider and time and -- on revoke -- deletes
     * every cached translation of the auction in the SAME transaction. Returns whether the stored value changed.
     */
    fun set(
        auctionId: Uuid,
        consent: Boolean,
        actorId: Uuid,
        now: LocalDateTime,
    ): Boolean {
        val row =
            AuctionTable
                .select(AuctionTable.translationConsent, AuctionTable.translationConsentAt)
                .where { AuctionTable.id eq auctionId }
                .singleOrNull() ?: throw NotFoundException("Auction not found")
        val changed = row[AuctionTable.translationConsent] != consent
        if (changed) {
            val previousAt = row[AuctionTable.translationConsentAt]
            val at = if (previousAt != null && now <= previousAt) previousAt.plusMillisecond() else now
            AuctionTable.update({ AuctionTable.id eq auctionId }) {
                it[translationConsent] = consent
                it[translationConsentBy] = actorId
                it[translationConsentAt] = at
            }
        }
        if (!consent) ContentTranslationStore.deleteForContent(type = TranslatableContentType.AUCTION, id = auctionId)
        return changed
    }

    /**
     * The seller is erased (DSGVO): the consent ENDS, the stored translations go, but `_by` and `_at` stay as the proof of the last decision
     * (Art. 7(1) DSGVO) and as the foreign-key anchor. Runs in the caller's transaction.
     */
    fun endForErasure(auctionIds: Collection<Uuid>) {
        if (auctionIds.isEmpty()) return
        auctionIds.chunked(CHUNK).forEach { chunk ->
            AuctionTable.update({ (AuctionTable.id inList chunk) and (AuctionTable.translationConsent eq true) }) {
                it[translationConsent] = false
            }
        }
        ContentTranslationStore.deleteForContents(type = TranslatableContentType.AUCTION, ids = auctionIds)
    }

    private const val CHUNK = 500

    private fun LocalDateTime.plusMillisecond(): LocalDateTime = toInstant(TimeZone.UTC).plus(1.milliseconds).toLocalDateTime(TimeZone.UTC)
}
