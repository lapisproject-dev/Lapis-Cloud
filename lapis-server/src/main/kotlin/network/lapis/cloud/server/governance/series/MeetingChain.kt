package network.lapis.cloud.server.governance.series

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.386 -- the chain of Sitzungen (`meeting.previous_meeting_id`). There is NO unique constraint: legacy data may hold several successors of one
 * Sitzung and predecessors that were cancelled later (a replacement Sitzung may lie BEFORE its cancelled source). The invariants therefore live
 * here and count only the Sitzungen that are not cancelled: at most one live successor per Sitzung, the live chain is ordered by date, no cycles.
 * They are enforced on manual creation, on update and in the next-meeting decision; the series planner and the QUORUM_FAILED repeat Sitzung
 * link without that check (the code tolerates it: `successorOf` takes the earliest).
 * All functions run inside the caller's transaction.
 */
internal object MeetingChain {
    private const val MAX_CHAIN_STEPS = 1000

    /** The earliest successor that is not cancelled (tolerant of legacy duplicates), or `null`. */
    fun successorOf(id: Uuid): ResultRow? =
        MeetingTable
            .selectAll()
            .where { (MeetingTable.previousMeetingId eq id) and (MeetingTable.status neq MeetingStatus.CANCELLED) }
            .orderBy(MeetingTable.scheduledAt to SortOrder.ASC, MeetingTable.id to SortOrder.ASC)
            .limit(1)
            .singleOrNull()

    fun hasLiveSuccessor(id: Uuid): Boolean =
        MeetingTable
            .select(MeetingTable.id)
            .where { (MeetingTable.previousMeetingId eq id) and (MeetingTable.status neq MeetingStatus.CANCELLED) }
            .limit(1)
            .count() > 0

    /** Walks `previous_meeting_id` upwards from [start]; a cycle (or an absurdly long chain) is a conflict. */
    fun assertAcyclic(start: Uuid) {
        val seen = HashSet<Uuid>()
        var cursor: Uuid? = start
        var steps = 0
        while (cursor != null) {
            if (!seen.add(cursor) || ++steps > MAX_CHAIN_STEPS) throw ConflictException("Die Sitzungskette enthält einen Zyklus.")
            cursor =
                MeetingTable
                    .select(MeetingTable.previousMeetingId)
                    .where { MeetingTable.id eq cursor!! }
                    .singleOrNull()
                    ?.get(MeetingTable.previousMeetingId)
        }
    }

    /**
     * [newAt] must lie between the (live) previous and the (live) next Sitzung of [row]. Cancelled links do not count.
     */
    fun assertOrderOnReschedule(
        row: ResultRow,
        newAt: LocalDateTime,
    ) {
        val previous =
            row[MeetingTable.previousMeetingId]?.let { prevId ->
                MeetingTable.selectAll().where { MeetingTable.id eq prevId }.singleOrNull()
            }
        if (previous != null && previous[MeetingTable.status] != MeetingStatus.CANCELLED && previous[MeetingTable.scheduledAt] >= newAt) {
            throw ConflictException(ORDER_MESSAGE)
        }
        val next = successorOf(row[MeetingTable.id])
        if (next != null && next[MeetingTable.scheduledAt] <= newAt) throw ConflictException(ORDER_MESSAGE)
    }

    private const val ORDER_MESSAGE = "Der neue Termin muss zwischen der vorigen und der nächsten Sitzung liegen."
}
