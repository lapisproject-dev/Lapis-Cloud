package network.lapis.cloud.server.governance.agenda

import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.shared.domain.AgendaItemKind
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** The title of the "Sonstiges" item (a server-side German text, like the approval title; the client labels it itself). */
internal const val OTHER_BUSINESS_TITLE = "Sonstiges (ohne Beschlüsse)"

/**
 * V1.9.386 -- the ONE place that decides the position of a new agenda item and guards the "Sonstiges" item ([AgendaItemKind.OTHER_BUSINESS]),
 * which is always the LAST item of a Sitzung and never carries a motion or a resolution (§ 32 BGB: a resolution needs its subject in the
 * invitation). Every code path that inserts an `agenda_item` goes through [positionForAppend] / [positionForRequested]; the
 * `AgendaItemInsertTripwireTest` fails when a new inserting file does not use this object. Runs inside the caller's transaction.
 *
 * `uq_agenda_item_position` (UNIQUE meeting_id, position): the Sonstiges row is always moved to max+1 FIRST, then the freed position is
 * returned -- two steps, never a collision.
 */
internal object AgendaOrdering {
    fun otherBusinessItem(meetingId: Uuid): ResultRow? =
        AgendaItemTable
            .selectAll()
            .where { (AgendaItemTable.meetingId eq meetingId) and (AgendaItemTable.kind eq AgendaItemKind.OTHER_BUSINESS) }
            .limit(1)
            .singleOrNull()

    private fun maxPosition(meetingId: Uuid): Int =
        AgendaItemTable
            .select(AgendaItemTable.position)
            .where { AgendaItemTable.meetingId eq meetingId }
            .maxOfOrNull { it[AgendaItemTable.position] } ?: 0

    /** The position for a new item at the end of the agenda, but before "Sonstiges" (which is pushed one further back). */
    fun positionForAppend(meetingId: Uuid): Int {
        val other = otherBusinessItem(meetingId)
        val max = maxPosition(meetingId)
        if (other == null) return max + 1
        val freed = other[AgendaItemTable.position]
        AgendaItemTable.update({ AgendaItemTable.id eq other[AgendaItemTable.id] }) { it[position] = max + 1 }
        return freed
    }

    /** [requested] clamped so that nothing lands behind "Sonstiges". */
    fun positionForRequested(
        meetingId: Uuid,
        requested: Int,
    ): Int {
        val other = otherBusinessItem(meetingId) ?: return requested
        return if (requested >= other[AgendaItemTable.position]) positionForAppend(meetingId) else requested
    }

    /** Inserts the "Sonstiges" item at the end. At most one per Sitzung. The caller holds the Sitzung lock. Returns the item id. */
    fun appendOtherBusiness(meetingId: Uuid): Uuid {
        if (otherBusinessItem(meetingId) != null) throw ConflictException("Diese Sitzung hat bereits einen Punkt „Sonstiges“.")
        val id = Uuid.random()
        val position = maxPosition(meetingId) + 1
        AgendaItemTable.insert {
            it[AgendaItemTable.id] = id
            it[AgendaItemTable.meetingId] = meetingId
            it[AgendaItemTable.position] = position
            it[title] = OTHER_BUSINESS_TITLE
            it[description] = null
            it[kind] = AgendaItemKind.OTHER_BUSINESS
        }
        return id
    }

    /** Refuses motions, resolutions and votes on "Sonstiges". */
    fun requireDecidable(agendaItemId: Uuid) {
        val kind =
            AgendaItemTable
                .select(AgendaItemTable.kind)
                .where { AgendaItemTable.id eq agendaItemId }
                .singleOrNull()
                ?.get(AgendaItemTable.kind)
        if (kind == AgendaItemKind.OTHER_BUSINESS) {
            throw ConflictException(
                "Zum Punkt „Sonstiges“ sind keine Anträge und Abstimmungen möglich. Beschlussgegenstände müssen in der Einladung stehen.",
            )
        }
    }
}
