package network.lapis.cloud.server.events.series

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.EventSeriesTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.ZoneId
import kotlin.uuid.Uuid

/**
 * V1.9.356 -- a series "line": one `event_series` root plus every segment split off or extended from it (`split_from_series_id`).
 * Every function runs in the caller's transaction.
 *
 * **Global lock order** (docs/architecture/event-series.adoc, never deviate): 1. the line (`event_series`: the ROOT row first, then the
 * other segments in ascending id order), 2. `event` rows ascending, 3. room rows ascending, 4. `AuditLogRecorder.record`, always last.
 * The root row is the mutex of the line: every writer takes it first and it never changes, so a segment inserted concurrently cannot cause
 * an out-of-order acquisition. Whoever sets or removes `cover_image_id` of, or hard-deletes, an event with a `series_id` takes this lock
 * BEFORE the event row lock.
 */
internal object EventSeriesLineage {
    private const val MAX_ANCESTORS = 256
    private const val MAX_SEGMENTS = 512
    private const val MAX_LOCK_ATTEMPTS = 5

    data class Segment(
        val id: Uuid,
        val rrule: String,
        val dtstart: LocalDateTime,
        val zone: ZoneId,
        val durationMinutes: Int,
        val extraDates: Set<LocalDateTime>,
    )

    data class Lineage(
        val rootId: Uuid,
        val segments: List<Segment>,
    ) {
        val segmentIds: List<Uuid> get() = segments.map { it.id }

        fun segment(id: Uuid): Segment = segments.first { it.id == id }
    }

    fun rootOf(seriesId: Uuid): Uuid {
        var current = seriesId
        val seen = mutableSetOf(current)
        repeat(MAX_ANCESTORS) {
            val parent = EventStore.getSeriesOrThrow(current)[EventSeriesTable.splitFromSeriesId] ?: return current
            if (!seen.add(parent)) throw ConflictException("Die Serie ist fehlerhaft verkettet.")
            current = parent
        }
        throw ConflictException("Die Serie ist fehlerhaft verkettet.")
    }

    fun segmentsOf(rootId: Uuid): List<ResultRow> {
        val result = mutableListOf<ResultRow>(EventStore.getSeriesOrThrow(rootId))
        val seen = mutableSetOf(rootId)
        var frontier = listOf(rootId)
        while (frontier.isNotEmpty()) {
            val children =
                EventSeriesTable
                    .selectAll()
                    .where { EventSeriesTable.splitFromSeriesId inList frontier }
                    .toList()
                    .filter { seen.add(it[EventSeriesTable.id]) }
            result += children
            if (result.size > MAX_SEGMENTS) throw ConflictException("Die Serie hat zu viele Abschnitte.")
            frontier = children.map { it[EventSeriesTable.id] }
        }
        return result
    }

    /** Reads the line without locking (previews, the translation sibling lookup). */
    fun load(anySeriesId: Uuid): Lineage {
        val root = rootOf(anySeriesId)
        return toLineage(rootId = root, rows = segmentsOf(root))
    }

    /** `SELECT ... FOR UPDATE` on every segment (root first), re-read until the segment set is stable. */
    fun lockLineage(anySeriesId: Uuid): Lineage {
        val root = rootOf(anySeriesId)
        lockSeries(root)
        var rows = segmentsOf(root)
        repeat(MAX_LOCK_ATTEMPTS) {
            val ids = rows.map { it[EventSeriesTable.id] }
            ids.filter { it != root }.sortedBy { it.toString() }.forEach { lockSeries(it) }
            val after = segmentsOf(root)
            if (after.map { it[EventSeriesTable.id] }.toSet() == ids.toSet()) return toLineage(rootId = root, rows = after)
            rows = after
        }
        throw ConflictException("Die Serie wird gerade bearbeitet -- bitte erneut versuchen.")
    }

    private fun lockSeries(id: Uuid) {
        EventSeriesTable
            .selectAll()
            .where { EventSeriesTable.id eq id }
            .forUpdate()
            .singleOrNull()
    }

    private fun toLineage(
        rootId: Uuid,
        rows: List<ResultRow>,
    ): Lineage {
        val extras = EventStore.extraDatesOf(rows.map { it[EventSeriesTable.id] })
        return Lineage(
            rootId = rootId,
            segments =
                rows
                    .map {
                        val id = it[EventSeriesTable.id]
                        Segment(
                            id = id,
                            rrule = it[EventSeriesTable.rrule],
                            dtstart = it[EventSeriesTable.dtstart],
                            zone = ZoneId.of(it[EventSeriesTable.timezone]),
                            durationMinutes = it[EventSeriesTable.durationMinutes],
                            extraDates = extras[id] ?: emptySet(),
                        )
                    }.sortedBy { it.id.toString() },
        )
    }

    /** The RRULE occurrences of a segment alone (without the additional dates). */
    fun ruleOccurrencesOf(segment: Segment): List<LocalDateTime> =
        RecurrenceExpander.expand(rrule = segment.rrule, dtstart = segment.dtstart, zone = segment.zone)

    fun occurrencesOf(segment: Segment): List<LocalDateTime> = (ruleOccurrencesOf(segment) + segment.extraDates).distinct().sorted()

    /** The segment with the latest last occurrence (an extension goes there). */
    fun youngestSegment(lineage: Lineage): Segment = lineage.segments.maxBy { occurrencesOf(it).lastOrNull() ?: it.dtstart }

    fun rowsOf(lineage: Lineage): List<ResultRow> =
        EventTable
            .selectAll()
            .where { EventTable.seriesId inList lineage.segmentIds }
            .toList()
            .sortedBy { it[EventTable.seriesOriginalStart] ?: it[EventTable.startsAt] }

    /** THIS = the clicked row; ALL = every row of the line; FOLLOWING = every row of the line from the clicked occurrence on. */
    fun rowsInScope(
        lineage: Lineage,
        clicked: ResultRow,
        scope: EventSeriesEditScope,
    ): List<ResultRow> =
        when (scope) {
            EventSeriesEditScope.THIS -> listOf(clicked)
            EventSeriesEditScope.ALL -> rowsOf(lineage)
            EventSeriesEditScope.FOLLOWING -> {
                val from = clicked[EventTable.seriesOriginalStart] ?: clicked[EventTable.startsAt]
                rowsOf(lineage).filter { (it[EventTable.seriesOriginalStart] ?: it[EventTable.startsAt]) >= from }
            }
        }
}
