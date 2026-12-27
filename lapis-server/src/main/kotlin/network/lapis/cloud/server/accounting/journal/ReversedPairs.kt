package network.lapis.cloud.server.accounting.journal

import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

private const val CHUNK = 1_000

/**
 * V1.9.399: lists of single donations leave out a reversed entry AND its reversal. A donation can only be reversed within the same
 * calendar year (enforced by `reverseJournalEntry`), so a year's list never keeps one half of a pair.
 */
internal object ReversedPairs {
    /** The ids out of [entryIds] that are part of a reversal pair. Inside the caller's transaction. */
    fun excludedEntryIds(entryIds: Collection<Uuid>): Set<Uuid> =
        entryIds
            .distinct()
            .chunked(CHUNK)
            .flatMap { chunk ->
                JournalEntryReversalTable
                    .selectAll()
                    .where {
                        (JournalEntryReversalTable.reversedEntryId inList chunk) or (JournalEntryReversalTable.reversalEntryId inList chunk)
                    }.flatMap {
                        listOf(it[JournalEntryReversalTable.reversedEntryId], it[JournalEntryReversalTable.reversalEntryId])
                    }
            }.toSet()
}
