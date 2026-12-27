package network.lapis.cloud.server.governance.proxy

import network.lapis.cloud.server.db.generated.AttendanceTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.shared.domain.AttendanceStatus
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** The voting rights present in a meeting: people plus applying proxies. */
internal data class PresentVotingRights(
    val persons: Int,
    val proxies: Int,
    val representedIgnored: Boolean,
) {
    val total: Int get() = persons + proxies
}

/**
 * V1.9.402 -- THE one count of present voting rights (the quorum reads it). Without the proxy function: PRESENT and REPRESENTED, as before.
 * With it (R7): PRESENT people plus applying proxies whose holder is present and whose grantor is not; REPRESENTED does not count.
 * Applying: ACTIVE, or -- once the meeting is no longer planned -- ENDED because the meeting was closed, so the quorum of a held meeting
 * stays what it was (resolutions recorded or tallied afterwards, Protokoll).
 * Must run inside a transaction.
 */
internal fun presentVotingRights(
    meetingId: Uuid,
    eligible: Set<Uuid>,
    proxyEnabled: Boolean,
): PresentVotingRights {
    if (!proxyEnabled) {
        val persons = presentOrRepresentedRows(meetingId).count { it in eligible }
        return PresentVotingRights(persons = persons, proxies = 0, representedIgnored = false)
    }
    val present = presentMemberIds(meetingId)
    val persons = present.count { it in eligible }
    val proxies =
        applyingProxies(meetingId)
            .count {
                val grantor = it[VotingProxyTable.grantorMemberId]
                val holder = it[VotingProxyTable.holderMemberId]
                holder in present && holder in eligible && grantor !in present && grantor in eligible
            }
    val represented =
        AttendanceTable
            .selectAll()
            .where { (AttendanceTable.meetingId eq meetingId) and (AttendanceTable.status eq AttendanceStatus.REPRESENTED) }
            .any { it[AttendanceTable.memberId] in eligible }
    return PresentVotingRights(persons = persons, proxies = proxies, representedIgnored = represented)
}

/**
 * The proxies that count for the meeting, at most one per grantor (the latest declaration: a meeting that was set back to planned can
 * hold an ended and a newer row of the same person).
 */
private fun applyingProxies(meetingId: Uuid): Collection<ResultRow> {
    val closed =
        MeetingTable
            .selectAll()
            .where { MeetingTable.id eq meetingId }
            .singleOrNull()
            ?.get(MeetingTable.status)
            .let { it != null && it != MeetingStatus.PLANNED }
    return VotingProxyStore
        .ofMeeting(meetingId)
        .associateBy { it[VotingProxyTable.grantorMemberId] }
        .values
        .filter {
            it[VotingProxyTable.status] == VotingProxyStatus.ACTIVE ||
                (
                    closed &&
                        it[VotingProxyTable.status] == VotingProxyStatus.ENDED &&
                        it[VotingProxyTable.statusReason] == VotingProxyStatusReason.MEETING_CLOSED
                )
        }
}

/** The members recorded as PRESENT (not represented). */
internal fun presentMemberIds(meetingId: Uuid): Set<Uuid> =
    AttendanceTable
        .selectAll()
        .where { (AttendanceTable.meetingId eq meetingId) and (AttendanceTable.status eq AttendanceStatus.PRESENT) }
        .map { it[AttendanceTable.memberId] }
        .toSet()

/** The members recorded as present or represented (also used for the task roster of the general assembly). */
internal fun presentOrRepresentedRows(meetingId: Uuid): List<Uuid> =
    AttendanceTable
        .selectAll()
        .where {
            (AttendanceTable.meetingId eq meetingId) and
                (AttendanceTable.status inList listOf(AttendanceStatus.PRESENT, AttendanceStatus.REPRESENTED))
        }.map { it[AttendanceTable.memberId] }
