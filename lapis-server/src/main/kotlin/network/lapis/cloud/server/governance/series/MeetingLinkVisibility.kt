package network.lapis.cloud.server.governance.series

import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.MeetingLinkDto
import org.jetbrains.exposed.v1.core.ResultRow

/**
 * V1.9.386 -- the one rule for the previous/next links of a Sitzung: a link is offered only when the caller may open the linked Sitzung
 * (`getMeetingDetail` has no check beyond the login, so any signed-in caller) AND it belongs to the SAME committee. Otherwise no link at all --
 * no placeholder, no id.
 */
internal object MeetingLinkVisibility {
    @Suppress("UNUSED_PARAMETER")
    fun canOpen(
        current: CurrentMember,
        row: ResultRow,
    ): Boolean = true

    fun link(
        current: CurrentMember,
        from: ResultRow,
        linked: ResultRow?,
    ): MeetingLinkDto? {
        if (linked == null) return null
        if (linked[MeetingTable.committeeId] != from[MeetingTable.committeeId]) return null
        if (!canOpen(current = current, row = linked)) return null
        return MeetingLinkDto(
            id = linked[MeetingTable.id].toString(),
            title = linked[MeetingTable.title],
            scheduledAt = linked[MeetingTable.scheduledAt],
        )
    }
}
