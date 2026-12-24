package network.lapis.cloud.server.governance.session

import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.387 "Vorbereitungsnotizen" -- the ONE rule of who may use the private preparation notes of a Sitzung: the Sitzung's chair and its minute
 * taker, by a strict comparison with the two member ids stored on the Sitzung row. Nobody else, whatever else they are:
 *
 * - **Not [MeetingSessionAccess.roleOf]/[MeetingSessionAccess.rolesOf].** Those grant LEAD to the board, to an administrator and to the recording
 *   office of the committee; a note must not be readable by any of them (not even by an administrator).
 * - **No deputy.** A stand-in of the chair has no access unless he or she is the chair or the minute taker of this very Sitzung.
 * - The comparison reads the Sitzung row on EVERY call, so a change of the chair or the minute taker takes effect at once.
 *
 * Whatever the caller must not see -- an unknown or malformed id, a Sitzung without chair and minute taker, a caller who is neither -- is the SAME
 * [NotFoundException] ([MeetingSessionAccess.NOT_FOUND_MESSAGE]), raised before the note table or an agenda item is read: no existence oracle.
 * Must run inside a transaction.
 */
internal object MeetingPreparationNoteAccess {
    /** `true` only for the chair or the minute taker of [meeting]; a Sitzung without a chair or minute taker (`null`) matches nobody. */
    fun mayUse(
        current: CurrentMember,
        meeting: ResultRow,
    ): Boolean =
        meeting[MeetingTable.chairMemberId] == current.memberId ||
            meeting[MeetingTable.minuteTakerMemberId] == current.memberId

    /** The Sitzung row (`FOR UPDATE` with [lock]) or the one not-found. The right is checked AFTER the row is loaded and BEFORE anything else is read. */
    fun requireNoteMeeting(
        current: CurrentMember,
        meetingId: Uuid,
        lock: Boolean,
    ): ResultRow {
        val query = MeetingTable.selectAll().where { MeetingTable.id eq meetingId }
        val meeting = (if (lock) query.forUpdate() else query).singleOrNull()
        if (meeting == null || !mayUse(current = current, meeting = meeting)) {
            throw NotFoundException(MeetingSessionAccess.NOT_FOUND_MESSAGE)
        }
        return meeting
    }

    /** Notes are written only while the Sitzung is planned; once held or cancelled they are read-only. */
    fun isWritable(meeting: ResultRow): Boolean = meeting[MeetingTable.status] == MeetingStatus.PLANNED
}
