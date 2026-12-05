package network.lapis.cloud.server.events.series

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.EventStatus
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.domain.SeriesSkippedOccurrenceDto
import org.jetbrains.exposed.v1.core.ResultRow

/**
 * V1.9.356 -- the WRITE set of a series edit. A FOLLOWING / ALL write never touches an individually changed (detached) or a cancelled
 * occurrence; [skipPast] (cover and capture release) also leaves finished ones alone. THIS writes exactly the clicked row. The MEMBERSHIP set
 * of a split is a different thing (see `ScopePlan.membershipOriginalStarts`): never use the write set for re-pointing.
 */
internal object EventSeriesScopeClassifier {
    data class Classified(
        val write: List<ResultRow>,
        val skipped: List<SeriesSkippedOccurrenceDto>,
    )

    fun classify(
        rows: List<ResultRow>,
        scope: EventSeriesEditScope,
        wallNow: LocalDateTime,
        skipPast: Boolean,
    ): Classified {
        if (scope == EventSeriesEditScope.THIS) return Classified(write = rows, skipped = emptyList())
        val write = mutableListOf<ResultRow>()
        val skipped = mutableListOf<SeriesSkippedOccurrenceDto>()
        for (row in rows) {
            val reason =
                when {
                    row[EventTable.seriesDetached] -> SeriesSkipReason.DETACHED
                    row[EventTable.status] == EventStatus.CANCELLED -> SeriesSkipReason.CANCELLED
                    skipPast && row[EventTable.endsAt] < wallNow -> SeriesSkipReason.PAST
                    else -> null
                }
            if (reason == null) write += row else skipped += skippedDto(row = row, reason = reason)
        }
        return Classified(write = write, skipped = skipped)
    }

    fun skippedDto(
        row: ResultRow,
        reason: SeriesSkipReason,
    ): SeriesSkippedOccurrenceDto =
        SeriesSkippedOccurrenceDto(eventId = row[EventTable.id].toString(), startsAt = row[EventTable.startsAt], reason = reason)
}
