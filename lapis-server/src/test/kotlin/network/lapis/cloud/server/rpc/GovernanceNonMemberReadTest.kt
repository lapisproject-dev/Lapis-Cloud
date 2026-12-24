package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import network.lapis.cloud.server.conference.NoOpSecretBallotStreamGuard
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.server.security.GOVERNANCE_MEMBERS_ONLY_MESSAGE
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ForbiddenException

/**
 * V1.9.388 (SEC-03): everyone whose status is not ORGANIZATION_MEMBER reads nothing of the governance data -- not even with the ADMIN flag --
 * and gets one and the same refusal whether the id exists, is unknown or is malformed (no existence oracle).
 */
class GovernanceNonMemberReadTest :
    FunSpec({
        val members = ThrowawayMembers()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { members.cleanup() }

        val blocked = listOf(MemberStatus.FRIEND, MemberStatus.DONOR, MemberStatus.APPLICATION, MemberStatus.GUEST)

        test("non-members are refused by every governance read, with an id-independent message") {
            withServiceCaller {
                for (status in blocked) {
                    val who = members.create(email = "gov-$status@example.test", status = status)
                    val reads: List<suspend (GovernanceService) -> Any?> =
                        listOf(
                            { it.listCommittees() },
                            { it.listMeetings() },
                            { it.getMeetingDetail("00000000-0000-0000-0000-000000000abc") },
                            { it.getMeetingDetail("not-a-uuid") },
                            { it.listMotions() },
                            { it.getMotion("not-a-uuid") },
                            { it.listResolutions(committeeId = null, meetingId = null) },
                            { it.getAttendance("not-a-uuid") },
                            { it.listVotes(motionId = null, status = null) },
                            { it.listVoteBallots("not-a-uuid") },
                            { it.getVote("not-a-uuid") },
                            { it.checkQuorum("not-a-uuid") },
                            { it.generateProtocolDraft("not-a-uuid") },
                        )
                    for (read in reads) {
                        val outcome = call(caller = who) { c -> read(GovernanceService(call = c)) }
                        val error = outcome.exceptionOrNull()
                        error.shouldBeInstanceOf<ForbiddenException>()
                        error.message shouldBe GOVERNANCE_MEMBERS_ONLY_MESSAGE
                    }
                }
            }
        }

        test("non-members are refused by the election and systemic-consensus reads") {
            withServiceCaller {
                for (status in blocked) {
                    val who = members.create(email = "gov-el-$status@example.test", status = status)
                    val id = "00000000-0000-0000-0000-000000000abc"
                    val reads: List<suspend (ElectionService, SystemicConsensusService) -> Any?> =
                        listOf(
                            { e, _ -> e.listElections(motionId = null, status = null) },
                            { e, _ -> e.getElection(id) },
                            { e, _ -> e.getElection("not-a-uuid") },
                            { e, _ -> e.listCandidacies(id) },
                            { e, _ -> e.listElectionBoard(id) },
                            { e, _ -> e.listElectionBallots(id) },
                            { e, _ -> e.getElectionResult(id) },
                            { e, _ -> e.getElectionParticipation(id) },
                            { e, _ -> e.verifyReceipt(electionId = id, receiptCode = "x") },
                            { _, s -> s.listSystemicConsensuses(motionId = null, status = null) },
                            { _, s -> s.getSystemicConsensus(id) },
                            { _, s -> s.listResistanceBallots(id) },
                            { _, s -> s.getSystemicConsensusResult(id) },
                        )
                    for (read in reads) {
                        val outcome =
                            call(caller = who) { c ->
                                read(
                                    ElectionService(
                                        call = c,
                                        streamGuard = NoOpSecretBallotStreamGuard,
                                        votingRightPolicy = VotingRightPolicy.LEGACY,
                                    ),
                                    SystemicConsensusService(
                                        call = c,
                                        streamGuard = NoOpSecretBallotStreamGuard,
                                        votingRightPolicy = VotingRightPolicy.LEGACY,
                                    ),
                                )
                            }
                        val error = outcome.exceptionOrNull()
                        error.shouldBeInstanceOf<ForbiddenException>()
                        error.message shouldBe GOVERNANCE_MEMBERS_ONLY_MESSAGE
                    }
                }
            }
        }

        test("an ADMIN whose status is not ACTIVE is refused too (no role exception)") {
            withServiceCaller {
                val admin = members.create(email = "gov-admin-friend@example.test", status = MemberStatus.FRIEND, role = AccountRole.ADMIN)
                call(caller = admin) { c -> GovernanceService(call = c).listCommittees() }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<ForbiddenException>()
            }
        }

        test("an ACTIVE member still reads") {
            withServiceCaller {
                val active = members.create(email = "gov-active@example.test", status = MemberStatus.ACTIVE)
                call(caller = active) { c -> GovernanceService(call = c).listCommittees() }.isSuccess shouldBe true
                call(caller = active) { c -> GovernanceService(call = c).listMeetings() }.isSuccess shouldBe true
            }
        }
    })
