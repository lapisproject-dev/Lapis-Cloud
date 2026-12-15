package network.lapis.cloud.server.governance.series

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.webhook.WebhookEventPublisher
import network.lapis.cloud.shared.domain.MeetingCreationTrigger
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.WebhookEventType
import org.jetbrains.exposed.v1.jdbc.insert
import kotlin.uuid.Uuid

/**
 * V1.9.372 -- the ONE way a Sitzung row is inserted: the manual `createMeeting` and the series planner both go through here. Only inserts the row
 * and fires the `MEETING_CREATED` webhook; validation, the approval item and the audit entries stay with the caller (audit LAST: the chain lock).
 */
internal object MeetingCreation {
    fun insert(
        committeeId: Uuid,
        title: String,
        scheduledAt: LocalDateTime,
        location: String?,
        format: MeetingFormat,
        calledBy: Uuid?,
        chair: Uuid?,
        minuteTaker: Uuid?,
        trigger: MeetingCreationTrigger,
        seriesId: Uuid? = null,
        seriesSlot: LocalDateTime? = null,
        previousMeetingId: Uuid? = null,
        noticeDeadline: LocalDate? = null,
        motionDeadline: LocalDate? = null,
        replacesMeetingId: Uuid? = null,
        triggerSourceId: Uuid? = null,
        quorumRelief: Boolean = false,
        now: LocalDateTime,
    ): Uuid {
        val id = Uuid.random()
        MeetingTable.insert {
            it[MeetingTable.id] = id
            it[MeetingTable.committeeId] = committeeId
            it[MeetingTable.title] = title
            it[MeetingTable.scheduledAt] = scheduledAt
            it[MeetingTable.location] = location
            it[MeetingTable.format] = format
            it[MeetingTable.status] = MeetingStatus.PLANNED
            it[MeetingTable.calledBy] = calledBy
            it[MeetingTable.calledAt] = now
            it[MeetingTable.chairMemberId] = chair
            it[MeetingTable.minuteTakerMemberId] = minuteTaker
            it[MeetingTable.protocolDocumentId] = null
            it[MeetingTable.createdAt] = now
            it[MeetingTable.trigger] = trigger
            it[MeetingTable.seriesId] = seriesId
            it[MeetingTable.seriesSlot] = seriesSlot
            it[MeetingTable.previousMeetingId] = previousMeetingId
            it[MeetingTable.noticeDeadline] = noticeDeadline
            it[MeetingTable.motionDeadline] = motionDeadline
            it[MeetingTable.replacesMeetingId] = replacesMeetingId
            it[MeetingTable.triggerSourceId] = triggerSourceId
            it[MeetingTable.quorumRelief] = quorumRelief
        }
        WebhookEventPublisher.publish(eventType = WebhookEventType.MEETING_CREATED, entityId = id, occurredAt = now)
        return id
    }
}
