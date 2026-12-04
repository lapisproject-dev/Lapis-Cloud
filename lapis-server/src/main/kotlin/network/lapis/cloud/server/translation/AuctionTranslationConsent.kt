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
 * V1.9.348 (T5b) -- the ONLY writer of `auction.translation_consent` / `_by` / `_at` / `_text_version` (tripwire: `TranslationStructureTest`).
 *
 * `_by`/`_at` hold the LAST decision (grant or revoke; the CHECK `chk_auction_translation_consent` needs both while the consent is on) and are the
 * "generation" a running job compares against when it stores its result: a revoke followed by a re-grant always produces a strictly later `_at`.
 */
internal object AuctionTranslationConsent {
    /** V1.9.351: the version of the consent text shown today (2 = the translation may also happen on partner servers). */
    const val CURRENT_TEXT_VERSION: Short = 2

    /** What [set] did to the stored decision. [NONE] = nothing was written. */
    enum class ConsentChange { NONE, GRANTED, UPGRADED, REVOKED }

    /**
     * Runs in the caller's transaction, with the auction row ALREADY locked by the caller. Sets value, text version, decider and time and -- on
     * revoke -- deletes every cached translation of the auction in the SAME transaction. A grant on top of an older text version is an UPGRADE
     * (nothing is deleted); a revoke resets the version to 1.
     */
    fun set(
        auctionId: Uuid,
        consent: Boolean,
        actorId: Uuid,
        now: LocalDateTime,
    ): ConsentChange {
        val row =
            AuctionTable
                .select(
                    AuctionTable.translationConsent,
                    AuctionTable.translationConsentAt,
                    AuctionTable.translationConsentTextVersion,
                ).where { AuctionTable.id eq auctionId }
                .singleOrNull() ?: throw NotFoundException("Auction not found")
        val stored = row[AuctionTable.translationConsent]
        val change =
            when {
                consent && !stored -> ConsentChange.GRANTED
                consent && row[AuctionTable.translationConsentTextVersion] < CURRENT_TEXT_VERSION -> ConsentChange.UPGRADED
                !consent && stored -> ConsentChange.REVOKED
                else -> ConsentChange.NONE
            }
        if (change != ConsentChange.NONE) {
            val previousAt = row[AuctionTable.translationConsentAt]
            val at = if (previousAt != null && now <= previousAt) previousAt.plusMillisecond() else now
            AuctionTable.update({ AuctionTable.id eq auctionId }) {
                it[translationConsent] = consent
                it[translationConsentTextVersion] = if (consent) CURRENT_TEXT_VERSION else 1
                it[translationConsentBy] = actorId
                it[translationConsentAt] = at
            }
        }
        if (!consent) ContentTranslationStore.deleteForContent(type = TranslatableContentType.AUCTION, id = auctionId)
        return change
    }

    /**
     * The seller is erased (DSGVO): the consent ENDS, the stored translations go, but `_by` and `_at` stay as the proof of the last decision
     * (Art. 7(1) DSGVO) and as the foreign-key anchor; so does the text version. Runs in the caller's transaction.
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
