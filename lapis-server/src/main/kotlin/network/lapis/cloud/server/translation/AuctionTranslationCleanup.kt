package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.AuctionTable
import network.lapis.cloud.shared.domain.AuctionStatus
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.348 (T5b) -- the ONE way the auction files reach `content_translation` (tripwire: `TranslationStructureTest`). Opens NO transaction itself
 * and runs only inside the transaction of the writer, with the auction row already locked where one exists (lock order: auction row -> audit ->
 * `content_translation` LAST).
 */
internal object AuctionTranslationCleanup {
    /** The auction left the status OPEN (sale, Sofortkauf, accepted offer, closed without sale): its translations go in the same transaction. */
    fun onClosed(auctionId: Uuid): Int = ContentTranslationStore.deleteForContent(type = TranslatableContentType.AUCTION, id = auctionId)

    /** Before the auctions [auctionIds] are deleted: drops every translation of them. */
    fun onDeleted(auctionIds: Collection<Uuid>): Int =
        if (auctionIds.isEmpty()) 0 else ContentTranslationStore.deleteForContents(type = TranslatableContentType.AUCTION, ids = auctionIds)

    /** After title or description changed: drops every translation whose source hash is not the hash of the new text. */
    fun onTextChanged(
        auctionId: Uuid,
        title: String,
        description: String,
    ): Int =
        ContentTranslationStore.deleteStale(
            type = TranslatableContentType.AUCTION,
            id = auctionId,
            currentHashes = AuctionTranslationSource.hashes(AuctionTranslationSource.fields(title = title, description = description)),
        )

    /**
     * Drops the translations of auctions that are not live any more (`status == OPEN && endsAt > now`) or do not exist. The ids are selected in
     * Kotlin (a bounded cache), never with `NOT IN` over a subquery.
     */
    fun deleteExpired(now: LocalDateTime): Int {
        val stored = ContentTranslationStore.storedContentIds(TranslatableContentType.AUCTION)
        if (stored.isEmpty()) return 0
        val live = HashSet<Uuid>()
        stored.chunked(CHUNK).forEach { chunk ->
            AuctionTable
                .select(AuctionTable.id)
                .where {
                    (AuctionTable.id inList chunk) and (AuctionTable.status eq AuctionStatus.OPEN) and
                        (AuctionTable.endsAt greater now)
                }.forEach { live += it[AuctionTable.id] }
        }
        return ContentTranslationStore.deleteOrphansAndExpired(type = TranslatableContentType.AUCTION, liveIds = live)
    }

    /** The stored translations of the auctions [auctionIds] (the data export of their seller). */
    fun exportFor(auctionIds: Collection<Uuid>): List<ContentTranslationRow> =
        ContentTranslationStore.listForContents(type = TranslatableContentType.AUCTION, ids = auctionIds)

    /**
     * `SELECT ... FOR UPDATE` of the columns the translation store needs. Only locks and reads: it never settles anything (the lazy close of an
     * overdue auction belongs to the mutating methods of the service, never to a translation job).
     */
    fun lockAuction(id: Uuid): ResultRow? =
        AuctionTable
            .selectAll()
            .where { AuctionTable.id eq id }
            .forUpdate()
            .singleOrNull()

    private const val CHUNK = 500
}
