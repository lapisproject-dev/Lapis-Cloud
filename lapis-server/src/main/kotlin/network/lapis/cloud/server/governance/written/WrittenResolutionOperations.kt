package network.lapis.cloud.server.governance.written

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.audit.AuditLogRecorder
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.WrittenResolutionBallotTable
import network.lapis.cloud.server.db.generated.WrittenResolutionEligibleVoterTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.server.db.isUniqueViolation
import network.lapis.cloud.server.db.withSavepoint
import network.lapis.cloud.server.governance.deadline.DecisionDeadline
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.auditResolutionCreate
import network.lapis.cloud.server.rpc.electorateMemberIds
import network.lapis.cloud.server.rpc.insertWrittenResolutionResolution
import network.lapis.cloud.server.rpc.requireVotingMembership
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.canManageCommittee
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.server.security.isActiveCommitteeMember
import network.lapis.cloud.server.security.isPrivileged
import network.lapis.cloud.server.time.OrganizationTimeZone
import network.lapis.cloud.shared.domain.AuditAction
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.ResolutionDto
import network.lapis.cloud.shared.domain.ResolutionStatus
import network.lapis.cloud.shared.domain.WrittenResolutionCommitteeDto
import network.lapis.cloud.shared.domain.WrittenResolutionDto
import network.lapis.cloud.shared.domain.WrittenResolutionInput
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import network.lapis.cloud.shared.domain.WrittenResolutionSummaryDto
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val MAX_TITLE = 300
private const val MAX_TEXT = 4000
private const val MAX_LISTED = 200
private const val ID_CHUNK = 500
private val DECIDED = listOf(WrittenResolutionStatus.ADOPTED, WrittenResolutionStatus.REJECTED)

@Serializable
internal data class WrittenResolutionAuditSnapshot(
    val kind: String,
    val committeeId: String,
    val memberId: String? = null,
    val rule: String? = null,
    val majority: String? = null,
    val electorateCount: Int? = null,
    val status: String? = null,
    val reason: String? = null,
    val votesYes: Int? = null,
    val votesNo: Int? = null,
    val votesAbstain: Int? = null,
    val votesMissing: Int? = null,
)

/**
 * V1.9.402 -- written resolutions. Lock order: written_resolution row -> number series of the committee (only when a resolution is numbered) -> audit log
 * last. No notification, no network call, no proxy.
 */
internal class WrittenResolutionOperations(
    private val policy: VotingRightPolicy,
) {
    fun committees(current: CurrentMember): List<WrittenResolutionCommitteeDto> =
        transaction {
            CommitteeTable
                .selectAll()
                .where { (CommitteeTable.writtenResolutionEnabled eq true) and (CommitteeTable.active eq true) }
                .orderBy(CommitteeTable.name)
                .toList()
                .filter { current.canRecordForMeeting(it[CommitteeTable.id]) }
                .map {
                    WrittenResolutionCommitteeDto(
                        id = it[CommitteeTable.id].toString(),
                        name = it[CommitteeTable.name],
                        defaultRule = it[CommitteeTable.writtenResolutionDefaultRule],
                        defaultMajority = it[CommitteeTable.writtenResolutionDefaultMajority],
                    )
                }
        }

    fun previewElectorate(
        current: CurrentMember,
        committeeId: Uuid,
    ): Int =
        transaction {
            val committee = requireStartable(current = current, committeeId = committeeId)
            currentElectorate(committee).size
        }

    fun start(
        current: CurrentMember,
        committeeId: Uuid,
        input: WrittenResolutionInput,
    ): WrittenResolutionDto =
        transaction {
            val committee = requireStartable(current = current, committeeId = committeeId)
            val title = input.title.trim()
            val text = input.text.trim()
            if (title.isEmpty() || title.length > MAX_TITLE) throw ConflictException("Der Titel braucht 1 bis $MAX_TITLE Zeichen.")
            if (text.isEmpty() || text.length > MAX_TEXT) throw ConflictException("Der Beschlusstext braucht 1 bis $MAX_TEXT Zeichen.")
            if ((input.rule == WrittenResolutionRule.ALL_VOTE_MAJORITY) != (input.majority != null)) {
                throw ConflictException("Eine Mehrheit gehört genau zur Regel 'alle stimmen ab'.")
            }
            DecisionDeadline.requireValidForWrittenResolution(closesAt = input.closesAt, wallNow = OrganizationTimeZone.wallNow())
            val electorate = currentElectorate(committee)
            if (electorate.isEmpty()) throw ConflictException("Dieses Gremium hat derzeit keine stimmberechtigten Mitglieder.")
            val id = Uuid.random()
            val now = DbClock.nowLocalDateTime()
            WrittenResolutionTable.insert {
                it[WrittenResolutionTable.id] = id
                it[WrittenResolutionTable.committeeId] = committeeId
                it[WrittenResolutionTable.title] = title
                it[WrittenResolutionTable.text] = text
                it[rule] = input.rule
                it[majority] = input.majority
                it[status] = WrittenResolutionStatus.OPEN
                it[notReachedReason] = null
                it[startedBy] = current.memberId
                it[startedAt] = now
                it[closesAt] = input.closesAt
                it[electorateFrozenAt] = now
                it[electorateCount] = electorate.size
                it[decidedAt] = null
                it[resolutionId] = null
            }
            electorate.forEach { memberId ->
                WrittenResolutionEligibleVoterTable.insert {
                    it[WrittenResolutionEligibleVoterTable.id] = Uuid.random()
                    it[writtenResolutionId] = id
                    it[WrittenResolutionEligibleVoterTable.memberId] = memberId
                }
            }
            val dto = toDto(current = current, row = row(id))
            audit(
                actor = current,
                id = id,
                action = AuditAction.CREATE,
                snapshot =
                    WrittenResolutionAuditSnapshot(
                        kind = "START",
                        committeeId = committeeId.toString(),
                        rule = input.rule.name,
                        majority = input.majority?.name,
                        electorateCount = electorate.size,
                    ),
            )
            dto
        }

    fun cast(
        current: CurrentMember,
        id: Uuid,
        answer: ElectionAnswer,
    ): WrittenResolutionDto =
        transaction {
            val locked = lock(id)
            requireReadable(current = current, row = locked)
            if (locked[WrittenResolutionTable.status] != WrittenResolutionStatus.OPEN) {
                throw ConflictException("Dieser Umlaufbeschluss ist schon entschieden.")
            }
            DecisionDeadline.requireBeforeDeadline(
                closesAt = locked[WrittenResolutionTable.closesAt],
                wallNow = OrganizationTimeZone.wallNow(),
            )
            requireVotingMembership(policy = policy, memberId = current.memberId)
            val snapshot = snapshotIds(id)
            if (current.memberId !in snapshot) throw ForbiddenException()
            // R14: somebody of the frozen circle is no longer eligible -- it ends here, this answer is not recorded.
            if (electorateChanged(row = locked, snapshot = snapshot)) {
                val audits = finalizeIfDecided(row = locked, electorateChanged = true, actor = current)
                audits()
                return@transaction toDto(current = current, row = row(id))
            }
            try {
                withSavepoint(name = "written_resolution_ballot") {
                    WrittenResolutionBallotTable.insert {
                        it[WrittenResolutionBallotTable.id] = Uuid.random()
                        it[writtenResolutionId] = id
                        it[memberId] = current.memberId
                        it[WrittenResolutionBallotTable.answer] = answer
                        it[castAt] = DbClock.nowLocalDateTime()
                    }
                }
            } catch (e: Exception) {
                if (e.isUniqueViolation()) throw ConflictException("Sie haben bei diesem Umlaufbeschluss schon abgestimmt.")
                throw e
            }
            val decisionAudits = finalizeIfDecided(row = locked, electorateChanged = false, actor = current)
            val dto = toDto(current = current, row = row(id))
            // Audit entries last (global chain lock). The answer itself is never written to the log.
            audit(
                actor = current,
                id = id,
                action = AuditAction.UPDATE,
                snapshot =
                    WrittenResolutionAuditSnapshot(
                        kind = "BALLOT",
                        committeeId = locked[WrittenResolutionTable.committeeId].toString(),
                        memberId = current.memberId.toString(),
                    ),
            )
            decisionAudits()
            dto
        }

    fun get(
        current: CurrentMember,
        id: Uuid,
    ): WrittenResolutionDto =
        transaction {
            val existing = row(id)
            requireReadable(current = current, row = existing)
            if (isDue(existing)) settleLocked(id)
            toDto(current = current, row = row(id))
        }

    fun list(
        current: CurrentMember,
        committeeId: Uuid?,
    ): List<WrittenResolutionSummaryDto> =
        transaction {
            // Filter and cap in SQL: the cost of a call does not grow with the number of written resolutions.
            val query = WrittenResolutionTable.selectAll()
            val visible = visibleTo(current)
            val wanted = committeeId?.let { WrittenResolutionTable.committeeId eq it }
            listOfNotNull(visible, wanted).reduceOrNull<Op<Boolean>, Op<Boolean>> { a, b -> a and b }?.let { query.where { it } }
            val rows =
                query
                    .orderBy(WrittenResolutionTable.startedAt to SortOrder.DESC, WrittenResolutionTable.id to SortOrder.ASC)
                    .limit(MAX_LISTED)
                    .toList()
            val names =
                CommitteeTable
                    .selectAll()
                    .where { CommitteeTable.id inList rows.map { it[WrittenResolutionTable.committeeId] }.distinct() }
                    .associate { it[CommitteeTable.id] to it[CommitteeTable.name] }
            val ids = rows.map { it[WrittenResolutionTable.id] }
            val eligible =
                WrittenResolutionEligibleVoterTable
                    .selectAll()
                    .where {
                        (WrittenResolutionEligibleVoterTable.memberId eq current.memberId) and
                            (WrittenResolutionEligibleVoterTable.writtenResolutionId inList ids)
                    }.map { it[WrittenResolutionEligibleVoterTable.writtenResolutionId] }
                    .toSet()
            val answered =
                WrittenResolutionBallotTable
                    .selectAll()
                    .where {
                        (WrittenResolutionBallotTable.memberId eq current.memberId) and
                            (WrittenResolutionBallotTable.writtenResolutionId inList ids)
                    }.map { it[WrittenResolutionBallotTable.writtenResolutionId] }
                    .toSet()
            rows.map {
                val id = it[WrittenResolutionTable.id]
                WrittenResolutionSummaryDto(
                    id = id.toString(),
                    committeeId = it[WrittenResolutionTable.committeeId].toString(),
                    committeeName = names[it[WrittenResolutionTable.committeeId]].orEmpty(),
                    title = it[WrittenResolutionTable.title],
                    status = it[WrittenResolutionTable.status],
                    startedAt = it[WrittenResolutionTable.startedAt],
                    closesAt = it[WrittenResolutionTable.closesAt],
                    ownAnswerMissing =
                        it[WrittenResolutionTable.status] == WrittenResolutionStatus.OPEN && id in eligible && id !in answered,
                )
            }
        }

    /** The open ones, for the deadline poller. Must run inside a transaction. */
    fun openIds(): List<Uuid> =
        WrittenResolutionTable
            .select(WrittenResolutionTable.id)
            .where { WrittenResolutionTable.status eq WrittenResolutionStatus.OPEN }
            .orderBy(WrittenResolutionTable.closesAt to SortOrder.ASC, WrittenResolutionTable.id to SortOrder.ASC)
            .map { it[WrittenResolutionTable.id] }

    /** One transaction of the poller: ends a written resolution that is due (deadline or R14). */
    fun settle(id: Uuid) {
        transaction { if (isDue(row(id))) settleLocked(id) }
    }

    /** Whether the reader may see this one (also the right of the PDF route). Must run inside a transaction. */
    fun mayRead(
        current: CurrentMember,
        row: ResultRow,
    ): Boolean {
        val status = row[WrittenResolutionTable.status]
        // Adopted and rejected ones are in the resolution book, which every member reads.
        if (status in DECIDED) return true
        val committeeId = row[WrittenResolutionTable.committeeId]
        return current.isPrivileged ||
            row[WrittenResolutionTable.startedBy] == current.memberId ||
            inCircle(id = row[WrittenResolutionTable.id], memberId = current.memberId) ||
            current.isActiveCommitteeMember(committeeId)
    }

    /** [mayRead] as an SQL condition; `null` = everything. Keep both in step. */
    private fun visibleTo(current: CurrentMember): Op<Boolean>? {
        if (current.isPrivileged) return null
        // One check per committee that has written resolutions, not per resolution.
        val ownCommittees =
            WrittenResolutionTable
                .select(WrittenResolutionTable.committeeId)
                .withDistinct()
                .map { it[WrittenResolutionTable.committeeId] }
                .filter { current.isActiveCommitteeMember(it) }
        val circle =
            WrittenResolutionEligibleVoterTable
                .select(WrittenResolutionEligibleVoterTable.writtenResolutionId)
                .where { WrittenResolutionEligibleVoterTable.memberId eq current.memberId }
        return (WrittenResolutionTable.status inList DECIDED) or
            (WrittenResolutionTable.startedBy eq current.memberId) or
            (WrittenResolutionTable.id inSubQuery circle) or
            (WrittenResolutionTable.committeeId inList ownCommittees)
    }

    private fun requireReadable(
        current: CurrentMember,
        row: ResultRow,
    ) {
        if (!mayRead(current = current, row = row)) throw NotFoundException(NOT_FOUND)
    }

    private fun isDue(row: ResultRow): Boolean =
        row[WrittenResolutionTable.status] == WrittenResolutionStatus.OPEN &&
            (
                DecisionDeadline.isPastDeadline(
                    closesAt = row[WrittenResolutionTable.closesAt],
                    wallNow = OrganizationTimeZone.wallNow(),
                ) ||
                    electorateChanged(row = row, snapshot = snapshotIds(row[WrittenResolutionTable.id]))
            )

    private fun settleLocked(id: Uuid) {
        val locked = lock(id)
        if (locked[WrittenResolutionTable.status] != WrittenResolutionStatus.OPEN) return
        val changed = electorateChanged(row = locked, snapshot = snapshotIds(id))
        finalizeIfDecided(row = locked, electorateChanged = changed, actor = null)()
    }

    /** Writes the outcome when there is one and returns the audit writes of it (to be run LAST). The caller holds the row lock. */
    private fun finalizeIfDecided(
        row: ResultRow,
        electorateChanged: Boolean,
        actor: CurrentMember?,
    ): () -> Unit {
        val id = row[WrittenResolutionTable.id]
        val answers =
            WrittenResolutionBallotTable
                .selectAll()
                .where { WrittenResolutionBallotTable.writtenResolutionId eq id }
                .groupingBy { it[WrittenResolutionBallotTable.answer] }
                .eachCount()
        val yes = answers[ElectionAnswer.YES] ?: 0
        val no = answers[ElectionAnswer.NO] ?: 0
        val abstain = answers[ElectionAnswer.ABSTAIN] ?: 0
        val electorate = row[WrittenResolutionTable.electorateCount]
        val outcome =
            WrittenResolutionRules.decide(
                rule = row[WrittenResolutionTable.rule],
                majority = row[WrittenResolutionTable.majority],
                electorate = electorate,
                yes = yes,
                no = no,
                abstain = abstain,
                deadlinePassed =
                    DecisionDeadline.isPastDeadline(
                        closesAt = row[WrittenResolutionTable.closesAt],
                        wallNow = OrganizationTimeZone.wallNow(),
                    ),
                electorateChanged = electorateChanged,
            ) ?: return {}
        val committeeId = row[WrittenResolutionTable.committeeId]
        val missing = electorate - (yes + no + abstain)
        var resolution: ResolutionDto? = null
        if (outcome.status != WrittenResolutionStatus.NOT_REACHED) {
            val committee = CommitteeTable.selectAll().where { CommitteeTable.id eq committeeId }.single()
            resolution =
                insertWrittenResolutionResolution(
                    writtenResolutionId = id,
                    committeeId = committeeId,
                    committeeTypeName = committee[CommitteeTable.type].name,
                    title = row[WrittenResolutionTable.title],
                    text = row[WrittenResolutionTable.text],
                    votesYes = yes,
                    votesNo = no,
                    votesAbstain = abstain,
                    quorumMet = missing == 0,
                    status =
                        if (outcome.status == WrittenResolutionStatus.ADOPTED) ResolutionStatus.ADOPTED else ResolutionStatus.REJECTED,
                    recordedById = row[WrittenResolutionTable.startedBy],
                )
        }
        val written = resolution
        WrittenResolutionTable.update({ WrittenResolutionTable.id eq id }) {
            it[status] = outcome.status
            it[notReachedReason] = outcome.reason
            it[decidedAt] = DbClock.nowLocalDateTime()
            it[votesYes] = yes
            it[votesNo] = no
            it[votesAbstain] = abstain
            it[votesMissing] = missing
            it[resolutionId] = written?.let { dto -> Uuid.parse(dto.id) }
        }
        // No webhook: a thin event (design decision D8, see WebhookEventPublisher) only for what /api/v1 shows, and it does not show these.
        return {
            written?.let { auditResolutionCreate(resolution = it, current = actor) }
            audit(
                actor = actor,
                id = id,
                action = AuditAction.UPDATE,
                snapshot =
                    WrittenResolutionAuditSnapshot(
                        kind = "DECIDE",
                        committeeId = committeeId.toString(),
                        status = outcome.status.name,
                        reason = outcome.reason?.name,
                        votesYes = yes,
                        votesNo = no,
                        votesAbstain = abstain,
                        votesMissing = missing,
                    ),
            )
        }
    }

    private fun toDto(
        current: CurrentMember,
        row: ResultRow,
    ): WrittenResolutionDto {
        val id = row[WrittenResolutionTable.id]
        val committeeId = row[WrittenResolutionTable.committeeId]
        val status = row[WrittenResolutionTable.status]
        val open = status == WrittenResolutionStatus.OPEN
        val eligible = inCircle(id = id, memberId = current.memberId)
        val own =
            WrittenResolutionBallotTable
                .selectAll()
                .where {
                    (WrittenResolutionBallotTable.writtenResolutionId eq id) and
                        (WrittenResolutionBallotTable.memberId eq current.memberId)
                }.singleOrNull()
                ?.get(WrittenResolutionBallotTable.answer)
        val seesCount = row[WrittenResolutionTable.startedBy] == current.memberId || current.canManageCommittee(committeeId)
        return WrittenResolutionDto(
            id = id.toString(),
            committeeId = committeeId.toString(),
            committeeName =
                CommitteeTable.selectAll().where { CommitteeTable.id eq committeeId }.single()[CommitteeTable.name],
            title = row[WrittenResolutionTable.title],
            text = row[WrittenResolutionTable.text],
            rule = row[WrittenResolutionTable.rule],
            majority = row[WrittenResolutionTable.majority],
            status = status,
            notReachedReason = row[WrittenResolutionTable.notReachedReason],
            startedByDisplayName =
                MemberTable
                    .selectAll()
                    .where { MemberTable.id eq row[WrittenResolutionTable.startedBy] }
                    .single()[MemberTable.displayName],
            startedAt = row[WrittenResolutionTable.startedAt],
            closesAt = row[WrittenResolutionTable.closesAt],
            electorateFrozenAt = row[WrittenResolutionTable.electorateFrozenAt],
            electorateCount = row[WrittenResolutionTable.electorateCount],
            decidedAt = row[WrittenResolutionTable.decidedAt],
            // No result oracle: the figures exist only after the decision.
            votesYes = if (open) null else row[WrittenResolutionTable.votesYes],
            votesNo = if (open) null else row[WrittenResolutionTable.votesNo],
            votesAbstain = if (open) null else row[WrittenResolutionTable.votesAbstain],
            votesMissing = if (open) null else row[WrittenResolutionTable.votesMissing],
            resolutionNumber =
                row[WrittenResolutionTable.resolutionId]?.let { resolutionId ->
                    ResolutionTable
                        .selectAll()
                        .where { ResolutionTable.id eq resolutionId }
                        .singleOrNull()
                        ?.get(ResolutionTable.number)
                },
            ownAnswer = own,
            canVote =
                open &&
                    eligible &&
                    own == null &&
                    !DecisionDeadline.isPastDeadline(
                        closesAt = row[WrittenResolutionTable.closesAt],
                        wallNow = OrganizationTimeZone.wallNow(),
                    ),
            participationCount =
                if (open && seesCount) {
                    WrittenResolutionBallotTable
                        .selectAll()
                        .where { WrittenResolutionBallotTable.writtenResolutionId eq id }
                        .count()
                        .toInt()
                } else {
                    null
                },
        )
    }

    private fun requireStartable(
        current: CurrentMember,
        committeeId: Uuid,
    ): ResultRow {
        if (!current.canRecordForMeeting(committeeId)) throw ForbiddenException()
        val committee =
            CommitteeTable.selectAll().where { CommitteeTable.id eq committeeId }.singleOrNull()
                ?: throw NotFoundException("Committee $committeeId not found")
        if (!committee[CommitteeTable.writtenResolutionEnabled] || !committee[CommitteeTable.active]) {
            throw ForbiddenException("Der Umlaufbeschluss ist für dieses Gremium nicht eingeschaltet.")
        }
        return committee
    }

    /** Eligible today: electorate of the committee, ACTIVE and not anonymised. */
    private fun currentElectorate(committee: ResultRow): Set<Uuid> =
        electorateMemberIds(committeeRow = committee, scheduledDate = OrganizationTimeZone.today(), policy = policy)
            .chunked(ID_CHUNK)
            .flatMap { chunk ->
                MemberTable
                    .select(MemberTable.id)
                    .where {
                        (MemberTable.id inList chunk) and
                            (MemberTable.status eq MemberStatus.ACTIVE) and
                            MemberTable.anonymizedAt.isNull()
                    }.map { it[MemberTable.id] }
            }.toSet()

    private fun electorateChanged(
        row: ResultRow,
        snapshot: Set<Uuid>,
    ): Boolean {
        val committee =
            CommitteeTable.selectAll().where { CommitteeTable.id eq row[WrittenResolutionTable.committeeId] }.single()
        return !currentElectorate(committee).containsAll(snapshot)
    }

    private fun snapshotIds(id: Uuid): Set<Uuid> =
        WrittenResolutionEligibleVoterTable
            .selectAll()
            .where { WrittenResolutionEligibleVoterTable.writtenResolutionId eq id }
            .map { it[WrittenResolutionEligibleVoterTable.memberId] }
            .toSet()

    private fun inCircle(
        id: Uuid,
        memberId: Uuid,
    ): Boolean =
        WrittenResolutionEligibleVoterTable
            .selectAll()
            .where {
                (WrittenResolutionEligibleVoterTable.writtenResolutionId eq id) and
                    (WrittenResolutionEligibleVoterTable.memberId eq memberId)
            }.count() > 0

    fun row(id: Uuid): ResultRow =
        WrittenResolutionTable.selectAll().where { WrittenResolutionTable.id eq id }.singleOrNull() ?: throw NotFoundException(NOT_FOUND)

    private fun lock(id: Uuid): ResultRow =
        WrittenResolutionTable
            .selectAll()
            .where { WrittenResolutionTable.id eq id }
            .forUpdate()
            .singleOrNull()
            ?: throw NotFoundException(NOT_FOUND)

    private fun audit(
        actor: CurrentMember?,
        id: Uuid,
        action: AuditAction,
        snapshot: WrittenResolutionAuditSnapshot,
    ) {
        AuditLogRecorder.record(
            actorMemberId = actor?.memberId,
            actorRole = actor?.role,
            entityType = AuditEntityType.WRITTEN_RESOLUTION,
            entityId = id,
            action = action,
            after = Json.encodeToString(WrittenResolutionAuditSnapshot.serializer(), snapshot),
        )
    }

    companion object {
        const val NOT_FOUND = "Written resolution not found"
    }
}
