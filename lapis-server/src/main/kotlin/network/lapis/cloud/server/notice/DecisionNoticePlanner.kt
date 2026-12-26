package network.lapis.cloud.server.notice

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.ElectionBallotTable
import network.lapis.cloud.server.db.generated.ElectionParticipationTable
import network.lapis.cloud.server.db.generated.ElectionTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.NoticeDeliveryTable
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
import network.lapis.cloud.server.time.ServerClock
import network.lapis.cloud.shared.domain.ElectionStatus
import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.domain.SystemicConsensusStatus
import network.lapis.cloud.shared.domain.VoteStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** V1.9.397 -- "decision opened" notices of one motion that one recipient gets at most within [OPENED_NOTICE_WINDOW]. */
internal const val OPENED_NOTICE_LIMIT_PER_MOTION = 3
internal val OPENED_NOTICE_WINDOW = 24.hours

/** The notice rows of an opening are written just after the opening timestamp of the subject. */
private val OPENING_CLOCK_SLACK = 1.minutes

private val logger = KotlinLogging.logger {}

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

    /**
     * Writes the "decision opened" rows of one subject and returns how many eligible recipients were left out by the throttle
     * (V1.9.397, [OPENED_NOTICE_LIMIT_PER_MOTION] other subjects of the same motion within [OPENED_NOTICE_WINDOW]).
     *
     * **The caller holds the motion lock** (`MotionDecisionLock.lockMotion`) since the start of its transaction: it serialises two
     * openings of the same motion, so the count cannot be passed by two of them at once. The planner takes no lock itself (lock order:
     * motion -> subject -> conference room, see [network.lapis.cloud.server.rpc.MotionDecisionLock]).
     */
    fun onOpenedInTx(
        kind: DecisionKind,
        refId: Uuid,
        round: Int,
        meetingId: Uuid,
        policy: VotingRightPolicy,
    ): Int {
        // No switch, no rows -- and nothing is made up for later.
        if (!NotificationSwitch.decisionNoticesEnabled()) return 0
        val recipients = recipientsInTx(kind = kind, refId = refId, meetingId = meetingId, policy = policy)
        val motionId = motionIdOf(kind = kind, refId = refId)
        val now = DbClock.nowLocalDateTime()
        val since = (ServerClock.nowInstant() - OPENED_NOTICE_WINDOW).toLocalDateTime(ServerClock.zone)
        val throttled = throttledInTx(motionId = motionId, refId = refId, members = recipients, since = since, until = null)
        NoticeDeliveryStore.insertIfAbsentInTx(
            notices =
                (recipients - throttled).map {
                    NewNotice(
                        kind = NoticeKind.DECISION_OPENED,
                        decisionKind = kind,
                        refId = refId,
                        refSlot = round.toString(),
                        memberId = it,
                    )
                },
            now = now,
        )
        if (throttled.isNotEmpty()) {
            logger.info { "decision-opened notices suppressed subject=$refId motion=$motionId count=${throttled.size}" }
        }
        return throttled.size
    }

    /**
     * How many eligible recipients the throttle left out of the opening of this subject's current [round] -- computed, never stored: an
     * eligible recipient without a row for (subject, round) who at the moment of opening ([openedAt], UTC) had already reached the limit.
     * A recipient missing for any other reason (switch off at the time, joined later) is not counted.
     */
    fun suppressedInTx(
        kind: DecisionKind,
        refId: Uuid,
        round: Int,
        meetingId: Uuid,
        openedAt: LocalDateTime,
        policy: VotingRightPolicy,
    ): Int {
        val recipients = recipientsInTx(kind = kind, refId = refId, meetingId = meetingId, policy = policy)
        val told =
            NoticeDeliveryTable
                .select(NoticeDeliveryTable.memberId)
                .where {
                    (NoticeDeliveryTable.kind eq NoticeKind.DECISION_OPENED.name) and
                        (NoticeDeliveryTable.refId eq refId) and
                        (NoticeDeliveryTable.refSlot eq round.toString())
                }.mapNotNull { it[NoticeDeliveryTable.memberId] }
                .toSet()
        val missing = recipients - told
        if (missing.isEmpty()) return 0
        val opened = openedAt.toInstant(ServerClock.zone)
        return throttledInTx(
            motionId = motionIdOf(kind = kind, refId = refId),
            refId = refId,
            members = missing,
            since = (opened - OPENED_NOTICE_WINDOW).toLocalDateTime(ServerClock.zone),
            until = (opened + OPENING_CLOCK_SLACK).toLocalDateTime(ServerClock.zone),
        ).size
    }

    private fun motionIdOf(
        kind: DecisionKind,
        refId: Uuid,
    ): Uuid =
        when (kind) {
            DecisionKind.VOTE ->
                VoteTable.select(VoteTable.motionId).where { VoteTable.id eq refId }.single()[VoteTable.motionId]
            DecisionKind.ELECTION ->
                ElectionTable.select(ElectionTable.motionId).where { ElectionTable.id eq refId }.single()[ElectionTable.motionId]
            DecisionKind.CONSENSUS ->
                SystemicConsensusTable
                    .select(SystemicConsensusTable.motionId)
                    .where { SystemicConsensusTable.id eq refId }
                    .single()[SystemicConsensusTable.motionId]
        }

    /**
     * The [members] who already got (or are about to get) a "decision opened" notice for [OPENED_NOTICE_LIMIT_PER_MOTION] OTHER subjects
     * of [motionId] since [since]. Only a notice that was delivered or may still be delivered counts: ACCEPTED, INTERRUPTED, or PENDING of a
     * subject that is not aborted (an aborted subject's pending rows are never sent; SKIPPED, CANCELLED, RESTORED and FAILED reached nobody).
     */
    private fun throttledInTx(
        motionId: Uuid,
        refId: Uuid,
        members: Set<Uuid>,
        since: LocalDateTime,
        until: LocalDateTime?,
    ): Set<Uuid> {
        if (members.isEmpty()) return emptySet()
        val votes =
            VoteTable.select(VoteTable.id, VoteTable.status).where { VoteTable.motionId eq motionId }.associate {
                it[VoteTable.id] to (it[VoteTable.status] == VoteStatus.ABORTED)
            }
        val elections =
            ElectionTable.select(ElectionTable.id, ElectionTable.status).where { ElectionTable.motionId eq motionId }.associate {
                it[ElectionTable.id] to (it[ElectionTable.status] == ElectionStatus.ABORTED)
            }
        val consensuses =
            SystemicConsensusTable
                .select(SystemicConsensusTable.id, SystemicConsensusTable.status)
                .where { SystemicConsensusTable.motionId eq motionId }
                .associate {
                    it[SystemicConsensusTable.id] to (it[SystemicConsensusTable.status] == SystemicConsensusStatus.ABORTED)
                }
        val aborted: Map<Uuid, Boolean> = votes + elections + consensuses
        val others = aborted.keys - refId
        if (others.size < OPENED_NOTICE_LIMIT_PER_MOTION) return emptySet()
        val subjects = mutableMapOf<Uuid, MutableSet<Uuid>>()
        members.chunked(CHUNK).forEach { chunk ->
            NoticeDeliveryTable
                .select(NoticeDeliveryTable.memberId, NoticeDeliveryTable.refId, NoticeDeliveryTable.status)
                .where {
                    var condition =
                        (NoticeDeliveryTable.kind eq NoticeKind.DECISION_OPENED.name) and
                            (NoticeDeliveryTable.memberId inList chunk) and
                            (NoticeDeliveryTable.refId inList others.toList()) and
                            (NoticeDeliveryTable.createdAt greaterEq since)
                    if (until != null) condition = condition and (NoticeDeliveryTable.createdAt lessEq until)
                    condition
                }.forEach { row ->
                    val member = row[NoticeDeliveryTable.memberId] ?: return@forEach
                    val subject = row[NoticeDeliveryTable.refId]
                    val counts =
                        when (row[NoticeDeliveryTable.status]) {
                            NoticeStatus.ACCEPTED.name, NoticeStatus.INTERRUPTED.name -> true
                            NoticeStatus.PENDING.name -> aborted[subject] != true
                            else -> false
                        }
                    if (counts) subjects.getOrPut(member) { mutableSetOf() }.add(subject)
                }
        }
        return subjects.filterValues { it.size >= OPENED_NOTICE_LIMIT_PER_MOTION }.keys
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
