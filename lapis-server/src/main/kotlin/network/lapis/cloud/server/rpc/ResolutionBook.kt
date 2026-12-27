package network.lapis.cloud.server.rpc

import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.server.governance.agenda.AgendaOrdering
import network.lapis.cloud.server.governance.proxy.ProxyBallots
import network.lapis.cloud.server.governance.proxy.presentVotingRights
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MotionStatus
import network.lapis.cloud.shared.domain.QuorumResultDto
import network.lapis.cloud.shared.domain.ResolutionDto
import network.lapis.cloud.shared.domain.ResolutionInput
import network.lapis.cloud.shared.domain.ResolutionMode
import network.lapis.cloud.shared.domain.ResolutionSnapshot
import network.lapis.cloud.shared.domain.ResolutionStatus
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import kotlin.math.ceil
import kotlin.uuid.Uuid

/**
 * Änderungsantrag (V0.2.6): every [MotionStatus] that is NOT yet a terminal outcome -- used both
 * as "still amendable" ([GovernanceService.submitMotion]) and as the amendment-ordering guard's
 * "pending" set ([requireNoPendingAmendments]). [MotionStatus.WITHDRAWN]/[MotionStatus.RESOLVED]/
 * [MotionStatus.REJECTED]/[MotionStatus.REJECTED_PRELIMINARY] are the terminal statuses.
 */
internal val NON_TERMINAL_MOTION_STATUSES: Set<MotionStatus> =
    setOf(MotionStatus.SUBMITTED, MotionStatus.REVIEWED, MotionStatus.SCHEDULED, MotionStatus.POSTPONED)

/**
 * Änderungsantrag (V0.2.6) ordering guard: a main Motion (`amendsMotionId == null`) may not
 * finalize (transition to a terminal [MotionStatus]) while it still has any amendment in a
 * [NON_TERMINAL_MOTION_STATUSES] status -- voting on/adopting a main motion before its own
 * pending amendments have been decided would make [network.lapis.cloud.shared.domain.MotionDto
 * .effectiveText] ambiguous (an amendment adopted AFTER the main motion resolved could never
 * actually apply).
 *
 * Called from every path capable of transitioning a scheduled Motion to a terminal status --
 * [GovernanceService.resolveMotion] (Committee-Quorum) and [GovernanceService.closeVote]
 * (Meritokratische Vote) are the two paths where an amendment procedurally makes sense (adopting
 * a Sachantrag's text); `ElectionService.tally`/`SystemicConsensusService.evaluate` also call this
 * for full invariant soundness, since they too can transition a Motion carrying pending
 * amendments to RESOLVED/REJECTED/POSTPONED even though amending an Election's/
 * SystemicConsensus's underlying Motion has no real procedural meaning -- same "leaving it
 * unguarded would be a silent bypass of the same invariant" reasoning the Vote path already
 * needed. Must run inside an already-open `transaction {}` (all call sites do).
 */
internal fun requireNoPendingAmendments(motionId: Uuid) {
    val pending =
        MotionTable
            .selectAll()
            .where {
                (MotionTable.amendsMotionId eq motionId) and (MotionTable.status inList NON_TERMINAL_MOTION_STATUSES.toList())
            }.count()
    if (pending > 0) {
        throw ConflictException("Motion $motionId has $pending pending amendment(s); resolve/withdraw them first")
    }
}

/**
 * Shared resolution book write path -- originally private to [GovernanceService] (`computeQuorum`/
 * `nextResolutionNumber`/`insertResolutionRow`/`ResultRow.toResolutionDto`), extracted here
 * (Demokratische Electionen, V0.2.4) so `ElectionService.tally` can write into the *same*
 * resolution book [GovernanceService.recordResolution]/[GovernanceService.resolveMotion]/
 * [GovernanceService.closeVote] already use, tagged [ResolutionMode.DEMOCRATIC], without
 * duplicating the quorum-snapshot/Resolution-numbering logic. Behavior for the pre-existing three
 * call sites is unchanged by this extraction -- only the parameter shape of [insertResolutionRow]
 * and [computeQuorum] moved from taking a full `MeetingDto` to taking the `committeeId`/
 * `scheduledDate` primitives it actually needs, so `ElectionService` (which only ever looks up a
 * Meeting's raw row, never builds a full `MeetingDto`) does not have to construct one just to
 * call this.
 *
 * Must run inside an already-open `transaction {}` (all call sites do).
 */
internal fun computeQuorum(
    policy: VotingRightPolicy,
    meetingId: Uuid,
    committeeId: Uuid,
    scheduledDate: LocalDate,
    voteId: Uuid? = null,
    electionId: Uuid? = null,
    systemicConsensusId: Uuid? = null,
    excludedMemberIds: Set<Uuid> = emptySet(),
): QuorumResultDto {
    val committeeRow = CommitteeTable.selectAll().where { CommitteeTable.id eq committeeId }.single()
    val quorumPercent = committeeRow[CommitteeTable.quorumPercent]
    // V1.9.112: N comes from the electorate frozen when the decision (or, for the meeting as a whole, its first vote) was opened; only
    // meetings without any frozen decision use the live set. See frozenOrLiveElectorate.
    val electorate =
        frozenOrLiveElectorate(
            policy = policy,
            meetingId = meetingId,
            committeeRow = committeeRow,
            scheduledDate = scheduledDate,
            voteId = voteId,
            electionId = electionId,
            consensusId = systemicConsensusId,
        )
    // V1.9.201: the bidders of a tender are excluded from BOTH sides of the quorum on the award motion of that tender (see TenderConflicts).
    // Subtracted from whatever electorate was chosen above; no new electorate lookup.
    val eligible = electorate.memberIds - excludedMemberIds
    // V1.9.402: the ONE count of present voting rights (people, plus applying proxies when the committee has the function).
    val proxyEnabled = committeeRow[CommitteeTable.proxyEnabled]
    val present = presentVotingRights(meetingId = meetingId, eligible = eligible, proxyEnabled = proxyEnabled)
    val eligibleCount = eligible.size
    val requiredCount = requiredQuorumCount(eligibleCount = eligibleCount, quorumPercent = quorumPercent)
    return QuorumResultDto(
        meetingId = meetingId.toString(),
        eligibleMemberCount = eligibleCount,
        presentCount = present.total,
        requiredCount = requiredCount,
        quorumPercent = quorumPercent,
        met = present.total >= requiredCount,
        frozen = electorate.frozen,
        proxyCount = present.proxies,
        personsPresent = present.persons,
        representedExcluded = present.representedIgnored,
    )
}

/** The ONE rounding rule of the headcount quorum (shared with the expected quorum of the meeting answers). */
internal fun requiredQuorumCount(
    eligibleCount: Int,
    quorumPercent: Int,
): Int = ceil(eligibleCount * quorumPercent / 100.0).toInt()

/** V1.9.402 -- the resolutions of one committee: recorded in one of its meetings, or written resolutions of it. */
internal fun resolutionOfCommittee(committeeId: Uuid): Op<Boolean> =
    (ResolutionTable.meetingId inSubQuery MeetingTable.select(MeetingTable.id).where { MeetingTable.committeeId eq committeeId }) or
        (
            ResolutionTable.writtenResolutionId inSubQuery
                WrittenResolutionTable.select(WrittenResolutionTable.id).where { WrittenResolutionTable.committeeId eq committeeId }
        )

/**
 * `"<CommitteeType>-<Jahr>-<laufendeNummer>"` (e.g. `"EXECUTIVE_BOARD-2026-03"`). The running number is
 * `count(resolution where committee = X and year(decidedAt) = Y) + 1`, computed by loading this
 * Committee's Resolution rows for the year and filtering in Kotlin rather than a DB-side
 * `EXTRACT(YEAR FROM ...)` -- no DB sequence needed at this scale, and avoids a date-function that
 * behaves slightly differently between H2 and Postgres.
 *
 * Takes [lockResolutionNumberSeries] first, so two decisions of one committee (meeting and/or written resolution) that commit at the same
 * time cannot get the same number.
 */
internal fun nextResolutionNumber(
    committeeId: Uuid,
    committeeTypeName: String,
    year: Int,
): String {
    // V1.9.402: resolutions of the committee's meetings AND its written resolutions share one number series.
    lockResolutionNumberSeries(committeeId)
    val countThisYear =
        ResolutionTable
            .selectAll()
            .where { resolutionOfCommittee(committeeId) }
            .count { it[ResolutionTable.decidedAt].year == year }
    return "$committeeTypeName-$year-${(countThisYear + 1).toString().padStart(2, '0')}"
}

/**
 * V1.9.402 -- the mutex of one committee's number series, held until commit. PostgreSQL: a transaction advisory lock, **not** the
 * committee row -- a tally takes this lock and then locks members (seating), while `addMembership` locks a member and then the committee
 * row, so a row lock here could deadlock. H2 (tests only) has no advisory lock and locks the committee row.
 */
private fun lockResolutionNumberSeries(committeeId: Uuid) {
    if (currentDialect is PostgreSQLDialect) {
        TransactionManager.current().exec(
            stmt = "SELECT pg_advisory_xact_lock(hashtextextended('resolution-number:$committeeId', 0))",
            explicitStatementType = StatementType.SELECT,
        ) { it.next() }
    } else {
        CommitteeTable
            .selectAll()
            .where { CommitteeTable.id eq committeeId }
            .forUpdate()
            .single()
    }
}

/**
 * Shared insert path for [GovernanceService.recordResolution] and [GovernanceService.resolveMotion]
 * (V0.2.2), extended in V0.2.3 to also serve [GovernanceService.closeVote], in V0.2.4 to
 * also serve `ElectionService.tally`, and in V0.2.5 to also serve
 * `SystemicConsensusService.evaluate` -- what actually makes "resolution links into the existing
 * resolution book mechanism rather than creating a parallel one" true in code, not just in the DTO
 * shape. [resolutionMode]/[voteId]/[electionId]/[systemicConsensusId] default to the pre-V0.2.3
 * Committee-Quorum shape so [GovernanceService.recordResolution]/[GovernanceService.resolveMotion]
 * call sites stay source-compatible.
 *
 * `quorumMet` is still snapshotted for a [ResolutionMode.MERITOCRATIC]/[ResolutionMode
 * .DEMOCRATIC]/[ResolutionMode.SYSTEMIC_CONSENSUS] Resolution too (for the historical record),
 * even though the outcome itself is decided by LTR baskets, one-person-one-vote ballots or lowest
 * cumulative resistance, not by this headcount figure -- documented decision point carried over
 * from the V0.2.3 implementation plan's "Quorum interaction" note. A minimum-participation guard exists for the
 * figures of secret Electionen since V1.9.53 (`ElectionResultDisclosure.kt`, applied to every returned [ResolutionDto]
 * via [toResolutionDtos]); Voteen are still deferred.
 */
internal fun insertResolutionRow(
    policy: VotingRightPolicy,
    sId: Uuid,
    committeeId: Uuid,
    scheduledDate: LocalDate,
    input: ResolutionInput,
    recordedById: Uuid,
    resolutionMode: ResolutionMode = ResolutionMode.COMMITTEE_QUORUM,
    voteId: Uuid? = null,
    electionId: Uuid? = null,
    systemicConsensusId: Uuid? = null,
    excludedMemberIds: Set<Uuid> = emptySet(),
): ResolutionDto {
    // V1.9.386: no resolution on the "Sonstiges" item.
    input.agendaItemId?.let { AgendaOrdering.requireDecidable(Uuid.parse(it)) }
    val quorum =
        computeQuorum(
            policy = policy,
            meetingId = sId,
            committeeId = committeeId,
            scheduledDate = scheduledDate,
            voteId = voteId,
            electionId = electionId,
            systemicConsensusId = systemicConsensusId,
            excludedMemberIds = excludedMemberIds,
        )
    val committeeRow = CommitteeTable.selectAll().where { CommitteeTable.id eq committeeId }.single()
    val proxyEnabled = committeeRow[CommitteeTable.proxyEnabled]
    // V1.9.402: with the proxy function a headcount resolution cannot hold more votes than there are voting rights present.
    if (proxyEnabled &&
        resolutionMode == ResolutionMode.COMMITTEE_QUORUM &&
        input.votesYes + input.votesNo + input.votesAbstain > quorum.presentCount
    ) {
        throw ConflictException("Die Summe der Stimmen übersteigt die Zahl der anwesenden Stimmrechte (${quorum.presentCount}).")
    }
    val carriedVotes = electionId?.let(ProxyBallots::carriedBallotCount)
    val proxyVotes: Int? =
        when {
            resolutionMode == ResolutionMode.DEMOCRATIC && (proxyEnabled || (carriedVotes ?: 0) > 0) -> carriedVotes ?: 0
            resolutionMode == ResolutionMode.COMMITTEE_QUORUM && proxyEnabled -> quorum.proxyCount
            else -> null
        }
    val now = DbClock.nowLocalDateTime()
    val number =
        nextResolutionNumber(committeeId = committeeId, committeeTypeName = committeeRow[CommitteeTable.type].name, year = now.year)
    val id = Uuid.random()
    ResolutionTable.insert {
        it[ResolutionTable.id] = id
        it[ResolutionTable.meetingId] = sId
        it[proxyVoteCount] = proxyVotes
        it[agendaItemId] = input.agendaItemId?.let(Uuid::parse)
        it[ResolutionTable.number] = number
        it[title] = input.title
        it[text] = input.text
        it[votesYes] = input.votesYes
        it[votesNo] = input.votesNo
        it[votesAbstain] = input.votesAbstain
        it[quorumMet] = quorum.met
        it[status] = input.status
        it[decidedAt] = now
        it[recordedBy] = recordedById
        it[ResolutionTable.resolutionMode] = resolutionMode
        it[ResolutionTable.voteId] = voteId
        it[ResolutionTable.electionId] = electionId
        it[ResolutionTable.systemicConsensusId] = systemicConsensusId
    }
    return ResolutionTable
        .selectAll()
        .where { ResolutionTable.id eq id }
        .single()
        .toResolutionDto()
}

/**
 * V1.9.402 -- the resolution of a decided written resolution. There is no meeting and therefore no headcount quorum: [quorumMet] says
 * whether every member of the frozen circle answered.
 */
internal fun insertWrittenResolutionResolution(
    writtenResolutionId: Uuid,
    committeeId: Uuid,
    committeeTypeName: String,
    title: String,
    text: String,
    votesYes: Int,
    votesNo: Int,
    votesAbstain: Int,
    quorumMet: Boolean,
    status: ResolutionStatus,
    recordedById: Uuid,
): ResolutionDto {
    val now = DbClock.nowLocalDateTime()
    val id = Uuid.random()
    val number = nextResolutionNumber(committeeId = committeeId, committeeTypeName = committeeTypeName, year = now.year)
    ResolutionTable.insert {
        it[ResolutionTable.id] = id
        it[meetingId] = null
        it[ResolutionTable.writtenResolutionId] = writtenResolutionId
        it[agendaItemId] = null
        it[ResolutionTable.number] = number
        it[ResolutionTable.title] = title
        it[ResolutionTable.text] = text
        it[ResolutionTable.votesYes] = votesYes
        it[ResolutionTable.votesNo] = votesNo
        it[ResolutionTable.votesAbstain] = votesAbstain
        it[ResolutionTable.quorumMet] = quorumMet
        it[ResolutionTable.status] = status
        it[decidedAt] = now
        it[recordedBy] = recordedById
        it[resolutionMode] = ResolutionMode.WRITTEN_RESOLUTION
    }
    return ResolutionTable
        .selectAll()
        .where { ResolutionTable.id eq id }
        .single()
        .toResolutionDto()
}

/**
 * V0.5.3 GoBD audit-log helper for every [insertResolutionRow] call site (recordResolution,
 * resolveMotion, closeVote, `ElectionService.tally`, `SystemicConsensusService.evaluate`) --
 * CREATE only, a Resolution is never mutated after recording (see `14-audit-log.kuml.kts` file
 * header). Factored out so all five call sites produce the exact same [ResolutionSnapshot] shape
 * instead of re-deriving it -- fixes a V0.5.3-review finding where only [GovernanceService
 * .recordResolution] actually audited its Resolution and the other four call sites (which are the
 * vote-/election-/systemic-consensus-*decided* outcomes, not just administrative recording) wrote
 * no audit row at all.
 *
 * Deliberately NOT called from inside [insertResolutionRow] itself, even though that would remove
 * the need for every call site to remember to call this: [AuditLogRecorder.record]'s documented
 * deadlock-avoidance contract requires it to be the LAST database operation of the caller's
 * transaction that takes a row lock, but every call site except recordResolution performs further
 * row-locking writes (`MotionTable.update`/`VoteTable.update`/`ElectionTable.update`/
 * `CommitteeMembershipTable.update`, etc.) AFTER [insertResolutionRow] returns. Calling
 * [AuditLogRecorder.record] from inside [insertResolutionRow] would insert its chain-state row
 * lock into the middle of those transactions instead of at the end, reintroducing exactly the
 * lock-ordering hazard that KDoc warns about. Every call site therefore invokes this helper itself,
 * explicitly, as the true last locking operation of its own transaction -- see each call site for
 * the exact placement.
 */
internal fun auditResolutionCreate(
    resolution: ResolutionDto,
    current: CurrentMember?,
) {
    AuditLogRecorder.record(
        actorMemberId = current?.memberId,
        actorRole = current?.role,
        entityType = AuditEntityType.RESOLUTION,
        entityId = Uuid.parse(resolution.id),
        action = AuditAction.CREATE,
        before = null,
        after =
            Json.encodeToString(
                ResolutionSnapshot.serializer(),
                ResolutionSnapshot(
                    meetingId = resolution.meetingId,
                    number = resolution.number,
                    title = resolution.title,
                    text = resolution.text,
                    votesYes = resolution.votesYes,
                    votesNo = resolution.votesNo,
                    votesAbstain = resolution.votesAbstain,
                    quorumMet = resolution.quorumMet,
                    status = resolution.status,
                    decidedAt = resolution.decidedAt,
                    recordedBy = resolution.recordedById,
                    resolutionMode = resolution.resolutionMode,
                ),
            ),
    )
}

/**
 * V1.9.53 -- the ONLY public way from resolution rows to [ResolutionDto]s: one batch lookup decides which
 * resolutions stem from a secret election below the minimum participation and masks their figures (also for
 * rows written before V1.9.53 that still hold the real numbers). Must run inside a transaction.
 */
internal fun List<ResultRow>.toResolutionDtos(): List<ResolutionDto> {
    val withheld = withheldElectionIds(mapNotNull { it[ResolutionTable.electionId] })
    return map { it.toRawResolutionDto().withElectionDisclosure(withheld) }
}

internal fun ResultRow.toResolutionDto(): ResolutionDto = listOf(this).toResolutionDtos().single()

private fun ResultRow.toRawResolutionDto(): ResolutionDto =
    ResolutionDto(
        id = this[ResolutionTable.id].toString(),
        meetingId = this[ResolutionTable.meetingId]?.toString(),
        writtenResolutionId = this[ResolutionTable.writtenResolutionId]?.toString(),
        proxyVoteCount = this[ResolutionTable.proxyVoteCount],
        agendaItemId = this[ResolutionTable.agendaItemId]?.toString(),
        number = this[ResolutionTable.number],
        title = this[ResolutionTable.title],
        text = this[ResolutionTable.text],
        votesYes = this[ResolutionTable.votesYes],
        votesNo = this[ResolutionTable.votesNo],
        votesAbstain = this[ResolutionTable.votesAbstain],
        quorumMet = this[ResolutionTable.quorumMet],
        status = this[ResolutionTable.status],
        decidedAt = this[ResolutionTable.decidedAt],
        recordedById = this[ResolutionTable.recordedBy].toString(),
        recordedByDisplayName = resolutionRecorderDisplayName(this[ResolutionTable.recordedBy]).orEmpty(),
        resolutionMode = this[ResolutionTable.resolutionMode],
        voteId = this[ResolutionTable.voteId]?.toString(),
        electionId = this[ResolutionTable.electionId]?.toString(),
        systemicConsensusId = this[ResolutionTable.systemicConsensusId]?.toString(),
    )

private fun resolutionRecorderDisplayName(memberId: Uuid?): String? =
    memberId?.let { id ->
        MemberTable
            .selectAll()
            .where { MemberTable.id eq id }
            .singleOrNull()
            ?.get(MemberTable.displayName)
    }
