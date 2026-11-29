package network.lapis.cloud.server.translation

import kotlinx.datetime.LocalDate
import network.lapis.cloud.server.db.generated.CarpoolPostingTable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.uuid.Uuid

/**
 * V1.9.347 (T6) -- the ONE way the carpool files reach `content_translation` (tripwire: `TranslationStructureTest`). Opens NO transaction itself
 * and runs only inside the transaction of the writer, with the trip row already locked where one exists (lock order: trip -> participations ->
 * `content_translation` LAST).
 *
 * Every code path that deletes a trip or changes its notes calls it: update, delete, the retention poller, the member erasure. There is no
 * background cache to keep correct beyond [deleteExpired], which the retention poller runs so that a past trip loses its translations at once.
 */
internal object CarpoolTranslationCleanup {
    /** Before the trips [postingIds] are deleted: drops every translation of them. */
    fun onDeleted(postingIds: Collection<Uuid>): Int =
        if (postingIds.isEmpty()) 0 else ContentTranslationStore.deleteForContents(type = TranslatableContentType.CARPOOL, ids = postingIds)

    /** After the notes of a trip changed: drops every translation whose source hash is not the hash of [newNotes] (also when the notes are gone). */
    fun onNotesChanged(
        postingId: Uuid,
        newNotes: String?,
    ): Int =
        ContentTranslationStore.deleteStale(
            type = TranslatableContentType.CARPOOL,
            id = postingId,
            currentHashes = CarpoolTranslationSource.hashes(CarpoolTranslationSource.fields(newNotes)),
        )

    /**
     * Drops the translations of trips that are past (`departure_date < today`) or do not exist any more. The ids are selected in Kotlin (a bounded
     * cache), never with `NOT IN` over a subquery.
     */
    fun deleteExpired(today: LocalDate): Int {
        val stored = ContentTranslationStore.storedContentIds(TranslatableContentType.CARPOOL)
        if (stored.isEmpty()) return 0
        val live = HashSet<Uuid>()
        stored.chunked(CHUNK).forEach { chunk ->
            CarpoolPostingTable
                .select(CarpoolPostingTable.id)
                .where { (CarpoolPostingTable.id inList chunk) and (CarpoolPostingTable.departureDate greaterEq today) }
                .forEach { live += it[CarpoolPostingTable.id] }
        }
        return ContentTranslationStore.deleteOrphansAndExpired(type = TranslatableContentType.CARPOOL, liveIds = live)
    }

    /** The stored translations of the trips [postingIds] (the data export of their author). */
    fun exportFor(postingIds: Collection<Uuid>): List<ContentTranslationRow> =
        ContentTranslationStore.listForContents(type = TranslatableContentType.CARPOOL, ids = postingIds)

    private const val CHUNK = 500
}
