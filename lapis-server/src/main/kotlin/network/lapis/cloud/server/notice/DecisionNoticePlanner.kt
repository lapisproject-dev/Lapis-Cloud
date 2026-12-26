package network.lapis.cloud.server.notice

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.ElectionBallotTable
import network.lapis.cloud.server.db.generated.ElectionParticipationTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.SystemicConsensusBallotTable
import network.lapis.cloud.server.db.generated.SystemicConsensusParticipationTable
import network.lapis.cloud.server.db.generated.SystemicConsensusTable
import network.lapis.cloud.server.db.generated.VoteBallotTable
import network.lapis.cloud.server.db.generated.VoteTable
import network.lapis.cloud.server.governance.deadline.DecisionKind
import network.lapis.cloud.server.governance.deadline.plusWall
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.frozenOrLiveElectorate
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.SystemicConsensusStatus
import network.lapis.cloud.shared.domain.VoteStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/**
 * V1.9.396 -- who is told about a decision. Recipients are the electorate that counts for it ([frozenOrLiveElectorate], never the plain
 * committee membership), cut to organization members with the voting right who are not anonymized. So a friend, donor, guest or applicant can
 * never receive the title of a decision. Must run inside the transaction that opens the decision.
 */
internal object DecisionNoticePlanner {
    /** Reminder window before the deadline, and the minimum running time for a reminder to make sense. */
    private val REMIND_FROM = 24.hours
    private val REMIND_UNTIL = 1.hours
    private val MIN_RUNTIME = 48.hours
    private const val CHUNK = 500

    fun onOpenedInTx(
        kind: DecisionKind,
        refId: Uuid,
        round: Int,
        meetingId: Uuid,
        policy: VotingRightPolicy,
    ) {
        // No switch, no rows -- and nothing is made up for later.
        if (!NotificationSwitch.decisionNoticesEnabled()) return
        val recipients = recipientsInTx(kind = kind, refId = refId, meetingId = meetingId, policy = policy)
        NoticeDeliveryStore.insertIfAbsentInTx(
            notices =
                recipients.map {
                    NewNotice(
                        kind = NoticeKind.DECISION_OPENED,
                        decisionKind = kind,
                        refId = refId,
                        refSlot = round.toString(),
                        memberId = it,
                    )
                },
            now = DbClock.nowLocalDateTime(),
        )
    }

    /**
     * Reminders 24 h before the deadline for those who have not taken part yet (only the fact of participation is read, never a choice).
     * No page limit: a planned decision stays in the window, so a limit would serve the same page every pass and never the rest.
     */
    fun planRemindersInTx(
        policy: VotingRightPolicy,
        wallNow: LocalDateTime,
        now: LocalDateTime,
    ) {
        val from = wallNow.plusWall(REMIND_UNTIL)
        val to = wallNow.plusWall(REMIND_FROM)
        VoteTable
            .select(VoteTable.id, VoteTable.meetingId, VoteTable.openedAt, VoteTable.closesAt)
            .where {
                (VoteTable.status eq VoteStatus.OPEN) and VoteTable.closesAt.isNotNull() and
                    (VoteTable.closesAt greater from) and (VoteTable.closesAt lessEq to)
            }.toList()
            .forEach { row ->
                remind(
                    kind = DecisionKind.VOTE,
                    refId = row[VoteTable.id],
                    round = 1,
                    meetingId = row[VoteTable.meetingId],
                    openedAt = row[VoteTable.openedAt],
                    closesAt = row[VoteTable.closesAt]!!,
                    policy = policy,
                    now = now,
                )
            }
        ElectionTable
            .select(ElectionTable.id, ElectionTable.meetingId, ElectionTable.votingOpenedAt, ElectionTable.closesAt)
            .where {
                (ElectionTable.status eq ElectionStatus.OPEN) and ElectionTable.closesAt.isNotNull() and
                    (ElectionTable.closesAt greater from) and (ElectionTable.closesAt lessEq to)
            }.toList()
            .forEach { row ->
                val opened = row[ElectionTable.votingOpenedAt] ?: return@forEach
                remind(
                    kind = DecisionKind.ELECTION,
                    refId = row[ElectionTable.id],
                    round = 1,
                    meetingId = row[ElectionTable.meetingId],
                    openedAt = opened,
                    closesAt = row[ElectionTable.closesAt]!!,
                    policy = policy,
                    now = now,
                )
            }
        SystemicConsensusTable
            .selectAll()
            .where {
                (SystemicConsensusTable.status eq SystemicConsensusStatus.RATING) and SystemicConsensusTable.closesAt.isNotNull() and
                    (SystemicConsensusTable.closesAt greater from) and (SystemicConsensusTable.closesAt lessEq to)
            }.toList()
            .forEach { row ->
                val opened = row[SystemicConsensusTable.ratingOpenedAt] ?: return@forEach
                remind(
                    kind = DecisionKind.CONSENSUS,
                    refId = row[SystemicConsensusTable.id],
                    round = row[SystemicConsensusTable.round],
                    meetingId = row[SystemicConsensusTable.meetingId],
                    openedAt = opened,
                    closesAt = row[SystemicConsensusTable.closesAt]!!,
                    policy = policy,
                    now = now,
                )
            }
    }

    private fun remind(
        kind: DecisionKind,
        refId: Uuid,
        round: Int,
        meetingId: Uuid,
        openedAt: LocalDateTime,
        closesAt: LocalDateTime,
        policy: VotingRightPolicy,
        now: LocalDateTime,
    ) {
        if (closesAt < OrganizationTimeZone.wallNowOf(openedAt).plusWall(MIN_RUNTIME)) return
        val participated = participantsInTx(kind = kind, refId = refId, round = round)
        val recipients = recipientsInTx(kind = kind, refId = refId, meetingId = meetingId, policy = policy) - participated
        NoticeDeliveryStore.insertIfAbsentInTx(
            notices =
                recipients.map {
                    NewNotice(
                        kind = NoticeKind.DECISION_REMINDER,
                        decisionKind = kind,
                        refId = refId,
                        refSlot = round.toString(),
                        memberId = it,
                    )
                },
            now = now,
        )
    }

    private fun recipientsInTx(
        kind: DecisionKind,
        refId: Uuid,
        meetingId: Uuid,
        policy: VotingRightPolicy,
    ): Set<Uuid> {
        val meeting = MeetingTable.selectAll().where { MeetingTable.id eq meetingId }.single()
        val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq meeting[MeetingTable.committeeId] }.single()
        val electorate =
            frozenOrLiveElectorate(
                meetingId = meetingId,
                committeeRow = committee,
                scheduledDate = meeting[MeetingTable.scheduledAt].date,
                policy = policy,
                voteId = refId.takeIf { kind == DecisionKind.VOTE },
                electionId = refId.takeIf { kind == DecisionKind.ELECTION },
                consensusId = refId.takeIf { kind == DecisionKind.CONSENSUS },
            ).memberIds
        return electorate
            .chunked(CHUNK)
            .flatMap { chunk ->
                MemberTable
                    .select(MemberTable.id)
                    .where {
                        (MemberTable.id inList chunk) and
                            (MemberTable.status inList MemberStatusSets.ORGANIZATION_MEMBER.toList()) and
                            MemberTable.anonymizedAt.isNull() and
                            policy.condition()
                    }.map { it[MemberTable.id] }
            }.toSet()
    }

    private fun participantsInTx(
        kind: DecisionKind,
        refId: Uuid,
        round: Int,
    ): Set<Uuid> =
        when (kind) {
            DecisionKind.VOTE ->
                VoteBallotTable
                    .select(VoteBallotTable.memberId)
                    .where { VoteBallotTable.voteId eq refId }
                    .map { it[VoteBallotTable.memberId] }
            DecisionKind.ELECTION ->
                ElectionParticipationTable
                    .select(ElectionParticipationTable.memberId)
                    .where { ElectionParticipationTable.electionId eq refId }
                    .map { it[ElectionParticipationTable.memberId] } +
                    ElectionBallotTable
                        .select(ElectionBallotTable.memberId)
                        .where { (ElectionBallotTable.electionId eq refId) and ElectionBallotTable.memberId.isNotNull() }
                        .mapNotNull { it[ElectionBallotTable.memberId] }
            DecisionKind.CONSENSUS ->
                SystemicConsensusParticipationTable
                    .select(SystemicConsensusParticipationTable.memberId)
                    .where {
                        (SystemicConsensusParticipationTable.systemicConsensusId eq refId) and
                            (SystemicConsensusParticipationTable.round eq round)
                    }.map { it[SystemicConsensusParticipationTable.memberId] } +
                    SystemicConsensusBallotTable
                        .select(SystemicConsensusBallotTable.memberId)
                        .where {
                            (SystemicConsensusBallotTable.systemicConsensusId eq refId) and
                                (SystemicConsensusBallotTable.round eq round) and
                                SystemicConsensusBallotTable.memberId.isNotNull()
                        }.mapNotNull { it[SystemicConsensusBallotTable.memberId] }
        }.toSet()
}
