package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.governance.invitation.MeetingInvitationDispatchTable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

/** V1.9.386 -- "invited" in one place: the invitation was confirmed, or at least one dispatch row exists. */
internal object MeetingInvitationState {
    fun isInvited(meeting: ResultRow): Boolean =
        meeting[MeetingTable.invitationConfirmedAt] != null ||
            MeetingInvitationDispatchTable
                .select(MeetingInvitationDispatchTable.id)
                .where { MeetingInvitationDispatchTable.meetingId eq meeting[MeetingTable.id] }
                .limit(1)
                .count() > 0
}
