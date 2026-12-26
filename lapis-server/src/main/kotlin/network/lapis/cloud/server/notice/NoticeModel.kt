package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.server.time.ServerClock
import network.lapis.cloud.shared.domain.NotificationCategory

/** V1.9.396 -- what a ledger row of `notice_delivery` announces. */
internal enum class NoticeKind {
    DECISION_OPENED,
    DECISION_REMINDER,
    MEETING_REMINDER,
    EVENT_REMINDER,
    SHIFT_REMINDER,
    ;

    val isDecision: Boolean get() = this == DECISION_OPENED || this == DECISION_REMINDER
    val category: NotificationCategory get() = if (isDecision) NotificationCategory.DECISIONS else NotificationCategory.APPOINTMENTS
}

/** [PENDING] waits for the worker; everything else is final. [RESTORED] rows were PENDING in a restored backup and are never sent. */
internal enum class NoticeStatus { PENDING, ACCEPTED, SKIPPED, FAILED, INTERRUPTED, CANCELLED, RESTORED }

/** A class-B wall-clock value as the class-A UTC stamp of the same instant -- the ONE place this conversion happens for notices. */
internal fun wallToSystem(wall: LocalDateTime): LocalDateTime =
    ServerClock.wallToInstant(wall = wall, orgZone = OrganizationTimeZone.current()).toLocalDateTime(ServerClock.zone)
