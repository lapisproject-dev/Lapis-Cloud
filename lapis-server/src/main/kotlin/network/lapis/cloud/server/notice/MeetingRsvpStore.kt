package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MeetingRsvpTable
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.396 -- the ONLY writer of `meeting_rsvp` (a tripwire test enforces it). Deliberately separate from the attendance of a meeting.
 * Every function runs inside the caller's `transaction {}`.
 */
internal object MeetingRsvpStore {
    fun own(
        meetingId: Uuid,
        memberId: Uuid,
    ): MeetingRsvpAnswer? =
        MeetingRsvpTable
            .selectAll()
            .where { (MeetingRsvpTable.meetingId eq meetingId) and (MeetingRsvpTable.memberId eq memberId) }
            .singleOrNull()
            ?.let { MeetingRsvpAnswer.valueOf(it[MeetingRsvpTable.answer]) }

    fun answersOf(meetingId: Uuid): Map<Uuid, MeetingRsvpAnswer> =
        MeetingRsvpTable
            .selectAll()
            .where { MeetingRsvpTable.meetingId eq meetingId }
            .associate { it[MeetingRsvpTable.memberId] to MeetingRsvpAnswer.valueOf(it[MeetingRsvpTable.answer]) }

    /** `null` withdraws the answer. Safe against two concurrent first answers (`insertIgnore`, then update). */
    fun setInTx(
        meetingId: Uuid,
        memberId: Uuid,
        answer: MeetingRsvpAnswer?,
        now: LocalDateTime,
    ) {
        if (answer == null) {
            MeetingRsvpTable.deleteWhere { (MeetingRsvpTable.meetingId eq meetingId) and (MeetingRsvpTable.memberId eq memberId) }
            return
        }
        MeetingRsvpTable.insertIgnore {
            it[MeetingRsvpTable.meetingId] = meetingId
            it[MeetingRsvpTable.memberId] = memberId
            it[MeetingRsvpTable.answer] = answer.name
            it[updatedAt] = now
        }
        MeetingRsvpTable.update({ (MeetingRsvpTable.meetingId eq meetingId) and (MeetingRsvpTable.memberId eq memberId) }) {
            it[MeetingRsvpTable.answer] = answer.name
            it[updatedAt] = now
        }
    }

    fun deleteForMemberInTx(memberId: Uuid): Int = MeetingRsvpTable.deleteWhere { MeetingRsvpTable.memberId eq memberId }
}
