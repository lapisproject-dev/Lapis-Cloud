package network.lapis.cloud.server.rpc

import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.governance.session.MeetingSessionAccess
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.notice.MeetingRsvpStore
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.MeetingRsvpDto
import network.lapis.cloud.shared.domain.MeetingRsvpSummaryDto
import network.lapis.cloud.shared.domain.MeetingSessionRole
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/** The active members of the audience of a meeting. */
internal fun rsvpAudience(meeting: ResultRow): Set<Uuid> {
    val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq meeting[MeetingTable.committeeId] }.single()
    val eligible = eligibleMemberIds(committeeRow = committee, scheduledDate = meeting[MeetingTable.scheduledAt].date)
    return eligible
        .chunked(500)
        .flatMap { chunk ->
            MemberTable
                .select(MemberTable.id)
                .where {
                    (MemberTable.id inList chunk) and
                        (MemberTable.status eq MemberStatus.ACTIVE) and
                        MemberTable.anonymizedAt.isNull()
                }.map { it[MemberTable.id] }
        }.toSet()
}

internal fun isAnswerable(meeting: ResultRow): Boolean =
    meeting[MeetingTable.status] == MeetingStatus.PLANNED && OrganizationTimeZone.wallNow() < meeting[MeetingTable.scheduledAt]

internal fun leadsMeeting(
    current: CurrentMember,
    meeting: ResultRow,
): Boolean =
    MeetingSessionAccess.rolesOf(current = current, meeting = meeting).any {
        it == MeetingSessionRole.LEAD || it == MeetingSessionRole.MINUTES
    }

internal fun rsvpDto(
    meeting: ResultRow,
    current: CurrentMember,
    policy: VotingRightPolicy,
): MeetingRsvpDto {
    val id = meeting[MeetingTable.id]
    val audience = rsvpAudience(meeting)
    val summary =
        if (!leadsMeeting(current = current, meeting = meeting)) {
            null
        } else {
            val answers = MeetingRsvpStore.answersOf(id).filterKeys { it in audience }
            val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq meeting[MeetingTable.committeeId] }.single()
            val percent = committee[CommitteeTable.quorumPercent]
            val expected =
                if (percent <= 0) {
                    null
                } else {
                    val electorate =
                        electorateMemberIds(
                            policy = policy,
                            committeeRow = committee,
                            scheduledDate = meeting[MeetingTable.scheduledAt].date,
                        )
                    val coming = answers.count { it.value == MeetingRsvpAnswer.YES && it.key in electorate }
                    coming >= requiredQuorumCount(eligibleCount = electorate.size, quorumPercent = percent)
                }
            MeetingRsvpSummaryDto(
                yes = answers.count { it.value == MeetingRsvpAnswer.YES },
                no = answers.count { it.value == MeetingRsvpAnswer.NO },
                maybe = answers.count { it.value == MeetingRsvpAnswer.MAYBE },
                noAnswer = audience.size - answers.size,
                expectedQuorumReached = expected,
            )
        }
    return MeetingRsvpDto(
        own = MeetingRsvpStore.own(meetingId = id, memberId = current.memberId),
        canAnswer = current.memberId in audience && isAnswerable(meeting),
        summary = summary,
    )
}
