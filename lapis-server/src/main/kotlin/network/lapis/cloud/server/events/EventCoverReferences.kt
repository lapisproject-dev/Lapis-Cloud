package network.lapis.cloud.server.events

import kotlin.uuid.Uuid

/**
 * V1.9.356 -- several occurrences of a series share ONE cover file, so a file may only be deleted when no `event` row refers to it.
 *
 * [unreferenced] must run in the transaction that holds the line lock (series, see `EventSeriesLineage`) or the event row lock (no series),
 * and the caller deletes the returned files only AFTER that transaction committed. A crash in between leaves at most an orphaned file,
 * never a reference to a missing one.
 */
internal object EventCoverReferences {
    fun unreferenced(candidates: Set<Uuid>): Set<Uuid> = candidates.filterTo(LinkedHashSet()) { EventStore.countCoverReferences(it) == 0L }
}
