package network.lapis.cloud.server.events.series

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.events.EventCoverReferences
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.domain.SeriesSkippedOccurrenceDto
import network.lapis.cloud.shared.rpc.ConflictException
import kotlin.uuid.Uuid

/** V1.9.356 -- sets (or removes) the cover of one event or, for a series, of the scope. Runs in the caller's transaction. */
internal object EventSeriesCoverPropagation {
    data class CoverApplyResult(
        val changedEventIds: List<Uuid>,
        val skipped: List<SeriesSkippedOccurrenceDto>,
        /** Files no row refers to any more: delete them AFTER the commit. */
        val freedIds: Set<Uuid>,
        val eventFound: Boolean,
    )

    private val NOT_FOUND =
        CoverApplyResult(changedEventIds = emptyList(), skipped = emptyList(), freedIds = emptySet(), eventFound = false)

    fun apply(
        eventId: Uuid,
        scope: EventSeriesEditScope,
        newCoverId: Uuid?,
        wallNow: LocalDateTime,
    ): CoverApplyResult {
        val snapshot = EventStore.getEventOrNull(eventId) ?: return NOT_FOUND
        val seriesId = snapshot[EventTable.seriesId]
        if (seriesId == null) {
            EventStore.lockEventForUpdate(eventId) ?: return NOT_FOUND
            val previous = EventStore.setCoverImageId(id = eventId, coverImageId = newCoverId)
            return result(changed = listOf(eventId), skipped = emptyList(), previous = previous, newCoverId = newCoverId)
        }
        // Line first, then the event rows (global lock order).
        val lineage = EventSeriesLineage.lockLineage(seriesId)
        val clicked = EventStore.getEventOrNull(eventId) ?: return NOT_FOUND
        if (scope != EventSeriesEditScope.THIS && clicked[EventTable.seriesDetached]) {
            throw ConflictException("Dieser Termin wurde bereits aus der Serie gelöst.")
        }
        val rows = EventSeriesLineage.rowsInScope(lineage = lineage, clicked = clicked, scope = scope)
        (rows.map { it[EventTable.id] } + eventId).distinct().sortedBy { it.toString() }.forEach { EventStore.lockEventForUpdate(it) }
        // Re-read UNDER the locks: the reference cover and the classification must not be stale.
        val locked = EventStore.getEventOrNull(eventId) ?: return NOT_FOUND
        val fresh = EventSeriesLineage.rowsInScope(lineage = lineage, clicked = locked, scope = scope)
        val classified = EventSeriesScopeClassifier.classify(rows = fresh, scope = scope, wallNow = wallNow, skipPast = true)
        val reference = locked[EventTable.coverImageId]
        // A date without a picture has none of its own: it follows. Only a picture that differs from the clicked date's one is kept.
        val (targets, own) =
            classified.write.partition { it[EventTable.coverImageId] == null || it[EventTable.coverImageId] == reference }
        val ids = targets.map { it[EventTable.id] }
        EventStore.setCoverImageIdForEvents(ids = ids, coverImageId = newCoverId)
        return result(
            changed = ids,
            skipped =
                classified.skipped + own.map { EventSeriesScopeClassifier.skippedDto(row = it, reason = SeriesSkipReason.OWN_COVER_IMAGE) },
            previous = reference,
            newCoverId = newCoverId,
        )
    }

    private fun result(
        changed: List<Uuid>,
        skipped: List<SeriesSkippedOccurrenceDto>,
        previous: Uuid?,
        newCoverId: Uuid?,
    ): CoverApplyResult =
        CoverApplyResult(
            changedEventIds = changed,
            skipped = skipped,
            freedIds = EventCoverReferences.unreferenced(setOfNotNull(previous) - setOfNotNull(newCoverId)),
            eventFound = true,
        )
}
