package network.lapis.cloud.server.governance.attachments

import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.ProtocolDraftTable
import network.lapis.cloud.server.db.generated.ProtocolVersionTable
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.ProtocolDraftPhase
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** An agenda item together with the (locked) Sitzung it belongs to. [locked] = the attachments of the item are frozen. */
internal data class LockedAgendaItem(
    val itemId: Uuid,
    val meetingId: Uuid,
    val committeeId: Uuid,
    val locked: Boolean,
)

/**
 * V1.9.377 -- the ONE place that says when agenda attachments are frozen, and the lock order every write follows:
 * 1. an unlocked pre-read of item -> Sitzung, 2. the Sitzung row `FOR UPDATE` (the same row `removeAgendaItem`, `updateMeetingStatus` and
 * Protokoll `finalise` lock first, so an upload/delete is serialised against all of them), 3. the item read AGAIN (it may have been removed
 * meanwhile), 4. the right of the caller, 5. the freeze check, 6. count/insert/delete, 7. the audit entry LAST (it locks the chain row).
 * [MeetingTable] is not [network.lapis.cloud.server.db.generated.MemberTable]: a plain `forUpdate()` is correct here.
 */
internal object AgendaAttachmentLock {
    /**
     * Frozen when the Sitzung is HELD, or a Protokoll version exists (established), or the draft phase is LOCKED. A correction draft resets
     * the phase but the established version stays, hence both are checked. Reads in the caller's transaction; pass the LOCKED meeting row.
     */
    fun isLocked(meetingRow: ResultRow): Boolean {
        val meetingId = meetingRow[MeetingTable.id]
        if (meetingRow[MeetingTable.status] == MeetingStatus.HELD) return true
        if (ProtocolVersionTable
                .selectAll()
                .where { ProtocolVersionTable.meetingId eq meetingId }
                .limit(1)
                .any()
        ) {
            return true
        }
        return ProtocolDraftTable
            .selectAll()
            .where { (ProtocolDraftTable.meetingId eq meetingId) and (ProtocolDraftTable.phase eq ProtocolDraftPhase.LOCKED) }
            .limit(1)
            .any()
    }

    /** Read-only variant for `getMeetingDetail` (no lock needed: the flag is a display hint). */
    fun isLockedForMeeting(meetingId: Uuid): Boolean {
        val row = MeetingTable.selectAll().where { MeetingTable.id eq meetingId }.singleOrNull() ?: return false
        return isLocked(row)
    }

    /** `null` if the item (or its Sitzung) is gone. Otherwise the Sitzung row is locked and the item re-read under the lock. */
    fun lockForItemInTx(itemId: Uuid): LockedAgendaItem? {
        val meetingId =
            AgendaItemTable
                .select(AgendaItemTable.meetingId)
                .where { AgendaItemTable.id eq itemId }
                .singleOrNull()
                ?.get(AgendaItemTable.meetingId) ?: return null
        val meetingRow =
            MeetingTable
                .selectAll()
                .where { MeetingTable.id eq meetingId }
                .forUpdate()
                .singleOrNull() ?: return null
        // The item may have been removed between the pre-read and the lock (removeAgendaItem holds this same lock while it deletes).
        val stillThere =
            AgendaItemTable
                .select(AgendaItemTable.id)
                .where { (AgendaItemTable.id eq itemId) and (AgendaItemTable.meetingId eq meetingId) }
                .limit(1)
                .any()
        if (!stillThere) return null
        return LockedAgendaItem(
            itemId = itemId,
            meetingId = meetingId,
            committeeId = meetingRow[MeetingTable.committeeId],
            locked = isLocked(meetingRow),
        )
    }

    /** Unlocked, non-authoritative read for the pre-stream gate: item -> (meetingId, committeeId, locked); `null` if unknown. */
    fun peekItem(itemId: Uuid): LockedAgendaItem? {
        val meetingId =
            AgendaItemTable
                .select(AgendaItemTable.meetingId)
                .where { AgendaItemTable.id eq itemId }
                .singleOrNull()
                ?.get(AgendaItemTable.meetingId) ?: return null
        val meetingRow = MeetingTable.selectAll().where { MeetingTable.id eq meetingId }.singleOrNull() ?: return null
        return LockedAgendaItem(
            itemId = itemId,
            meetingId = meetingId,
            committeeId = meetingRow[MeetingTable.committeeId],
            locked = isLocked(meetingRow),
        )
    }
}
