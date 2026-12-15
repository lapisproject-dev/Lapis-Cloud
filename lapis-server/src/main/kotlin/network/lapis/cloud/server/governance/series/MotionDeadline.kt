package network.lapis.cloud.server.governance.series

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import org.jetbrains.exposed.v1.core.ResultRow

/**
 * V1.9.376 -- the motion deadline of a Sitzung. Frozen when the Sitzung is created (decision 5): `slot date - motion_deadline_days`. The day itself
 * still counts: a main motion may be scheduled up to and including the deadline, it is "passed" from the day after.
 */
internal object MotionDeadline {
    /** `null` = no deadline (no series, or a series without a motion deadline). */
    fun forSlot(
        series: ResultRow?,
        at: LocalDateTime,
    ): LocalDate? = series?.get(MeetingSeriesTable.motionDeadlineDays)?.let { at.date.minus(it, DateTimeUnit.DAY) }

    fun isPassed(
        deadline: LocalDate?,
        today: LocalDate,
    ): Boolean = deadline != null && today > deadline
}
