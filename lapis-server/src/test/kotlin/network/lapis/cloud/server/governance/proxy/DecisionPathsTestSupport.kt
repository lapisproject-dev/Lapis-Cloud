package network.lapis.cloud.server.governance.proxy

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.conference.NoOpSecretBallotStreamGuard
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.ElectionBallotTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.server.governance.session.SessionScene
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.rpc.CommitteeDecisionSettings
import network.lapis.cloud.server.rpc.ElectionService
import network.lapis.cloud.server.rpc.MotionDecisionLock
import network.lapis.cloud.server.rpc.appointElectionBoardLocked
import network.lapis.cloud.server.rpc.insertResolutionRow
import network.lapis.cloud.server.rpc.lockElectionRow
import network.lapis.cloud.server.rpc.openElectionLocked
import network.lapis.cloud.server.rpc.openVotingLocked
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CommitteeDecisionSettingsInput
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.ElectionBallotInput
import network.lapis.cloud.shared.domain.ElectionOpenInput
import network.lapis.cloud.shared.domain.ElectionType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MotionStatus
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.ResolutionDto
import network.lapis.cloud.shared.domain.ResolutionInput
import network.lapis.cloud.shared.domain.ResolutionStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

internal fun adminOf(fx: SessionFixture): CurrentMember =
    fx.newMember(name = "DP Admin", role = AccountRole.ADMIN, status = MemberStatus.ACTIVE)

internal fun enableDecisionPaths(
    admin: CurrentMember,
    committee: Uuid,
    proxy: Boolean = true,
    max: Int = 1,
    admission: ProxyAdmissionMode = ProxyAdmissionMode.PER_MEETING,
    written: Boolean = true,
) {
    transaction {
        CommitteeDecisionSettings.apply(
            current = admin,
            committeeId = committee,
            input =
                CommitteeDecisionSettingsInput(
                    proxyEnabled = proxy,
                    proxyMaxPerHolder = max,
                    proxyAdmission = admission,
                    writtenResolutionEnabled = written,
                ),
        )
    }
}

/** A resolution of the Sitzung recorded through the production write path. */
internal fun recordQuorumResolution(
    s: SessionScene,
    yes: Int = 0,
): ResolutionDto =
    transaction {
        insertResolutionRow(
            policy = VotingRightPolicy.LEGACY,
            sId = s.meetingId,
            committeeId = s.committee,
            scheduledDate = network.lapis.cloud.server.governance.session.SESSION_MEETING_AT.date,
            input =
                ResolutionInput(
                    title = "Zulassung",
                    text = "Zulassung",
                    votesYes = yes,
                    votesNo = 0,
                    votesAbstain = 0,
                    status = ResolutionStatus.ADOPTED,
                ),
            recordedById = s.lead.memberId,
        )
    }

/** Opens a YES_NO election of the Sitzung through the production functions; the three board members are the first three peers. */
internal fun openYesNoElection(
    s: SessionScene,
    secret: Boolean = false,
): Uuid =
    transaction {
        val motion = Uuid.random()
        MotionTable.insert {
            it[id] = motion
            it[targetCommitteeId] = s.committee
            it[title] = "DP Antrag"
            it[rationale] = "DP"
            it[text] = "DP"
            it[submitterMemberId] = s.lead.memberId
            it[status] = MotionStatus.SCHEDULED
            it[submittedAt] = LocalDateTime(2026, 1, 1, 0, 0)
            it[reviewedBy] = s.lead.memberId
            it[reviewedAt] = LocalDateTime(2026, 1, 1, 0, 0)
            it[reviewNote] = null
            it[meetingId] = s.meetingId
            it[agendaItemId] = null
            it[resolutionId] = null
            it[withdrawnAt] = null
        }
        s.fx.motionIds += motion
        val election =
            openElectionLocked(
                current = s.lead,
                motionRow = MotionDecisionLock.lockMotion(motion),
                input =
                    ElectionOpenInput(
                        motionId = motion.toString(),
                        electionType = ElectionType.YES_NO,
                        secret = secret,
                        tallyThreshold = 2,
                        requiredMajorityPercent = 50,
                    ),
            )
        val board = s.peers.take(3)
        appointElectionBoardLocked(
            current = s.lead,
            electionRow = lockElectionRow(election),
            memberIds = board.map { it.memberId.toString() },
        )
        openVotingLocked(policy = VotingRightPolicy.LEGACY, current = board.first(), electionRow = lockElectionRow(election))
        election
    }

/** Runs [block] with a real request of [member], so the RPC service resolves the caller exactly as in production. */
internal suspend fun <T> asRequest(
    member: CurrentMember,
    block: suspend (ApplicationCall) -> T,
): Result<T> {
    var result: Result<T>? = null
    testApplication {
        routing {
            get("/x") {
                result = runCatching { block(call) }
                call.respondText("")
            }
        }
        client.get("/x") { header("X-Member-Id", member.memberId.toString()) }
    }
    return checkNotNull(result)
}

internal suspend fun castYes(
    voter: CurrentMember,
    election: Uuid,
    onBehalfOf: CurrentMember? = null,
) = asRequest(member = voter) { call ->
    ElectionService(call = call, streamGuard = NoOpSecretBallotStreamGuard, votingRightPolicy = VotingRightPolicy.LEGACY)
        .castElectionBallot(
            ElectionBallotInput(
                electionId = election.toString(),
                answer = ElectionAnswer.YES,
                onBehalfOfMemberId = onBehalfOf?.memberId?.toString(),
            ),
        )
}

/** (member, cast_by) of every ballot of the election. */
internal fun ballotsOf(election: Uuid): Set<Pair<Uuid?, Uuid?>> =
    transaction {
        ElectionBallotTable
            .selectAll()
            .where { ElectionBallotTable.electionId eq election }
            .map { it[ElectionBallotTable.memberId] to it[ElectionBallotTable.castByMemberId] }
            .toSet()
    }

internal fun auditCount(
    type: AuditEntityType,
    entityId: Uuid,
): Long =
    transaction {
        AuditLogEntryTable
            .selectAll()
            .where { (AuditLogEntryTable.entityType eq type) and (AuditLogEntryTable.entityId eq entityId) }
            .count()
    }
