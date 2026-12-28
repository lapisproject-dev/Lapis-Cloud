package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.VotingProxyStatus
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * V1.9.405 -- column-level coverage for the member foreign keys added by V207/V208: a person named ONLY in one such column gets it in
 * their export and in the erasure counters. A new member column in these tables fails the first test until it is added here.
 * (Deliberately local to these tables, not a repository-wide rule.)
 */
class DecisionPathsMemberColumnCoverageTest :
    FunSpec({
        val fx = SessionFixture()

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanup() }

        fun member() = fx.newMember().memberId

        fun meeting(): Pair<Uuid, Uuid> {
            val committee = fx.newCommittee()
            return committee to fx.newMeeting(committee = committee).first
        }

        /** column -> (contributor, seeder that puts [subject] only into that column) */
        val columns: Map<String, Pair<MemberPersonalDataContributor, (Uuid) -> Unit>> =
            mapOf(
                "voting_proxy.grantor_member_id" to
                    (
                        DecisionPathsPersonalData to { subject: Uuid ->
                            val (_, m) = meeting()
                            val holder = member()
                            transaction { seedProxy(meetingId = m, grantor = subject, holder = holder) }
                            Unit
                        }
                    ),
                "voting_proxy.holder_member_id" to
                    (
                        DecisionPathsPersonalData to { subject: Uuid ->
                            val (_, m) = meeting()
                            val grantor = member()
                            transaction { seedProxy(meetingId = m, grantor = grantor, holder = subject) }
                            Unit
                        }
                    ),
                "voting_proxy.recorded_by" to
                    (
                        DecisionPathsPersonalData to { subject: Uuid ->
                            val (_, m) = meeting()
                            val (grantor, holder) = member() to member()
                            transaction { seedProxy(meetingId = m, grantor = grantor, holder = holder, recordedBy = subject) }
                            Unit
                        }
                    ),
                "voting_proxy.status_changed_by" to
                    (
                        DecisionPathsPersonalData to { subject: Uuid ->
                            val (_, m) = meeting()
                            val (grantor, holder) = member() to member()
                            transaction {
                                seedProxy(
                                    meetingId = m,
                                    grantor = grantor,
                                    holder = holder,
                                    status = VotingProxyStatus.REVOKED,
                                    changedBy = subject,
                                )
                            }
                            Unit
                        }
                    ),
                "written_resolution.started_by" to
                    (
                        DecisionPathsPersonalData to { subject: Uuid ->
                            val (c, _) = meeting()
                            transaction { seedWrittenResolution(committeeId = c, startedBy = subject) }
                            Unit
                        }
                    ),
                "written_resolution_eligible_voter.member_id" to
                    (
                        DecisionPathsPersonalData to { subject: Uuid ->
                            val (c, _) = meeting()
                            val starter = member()
                            transaction { seedWrittenResolution(committeeId = c, startedBy = starter, eligible = listOf(subject)) }
                            Unit
                        }
                    ),
                "written_resolution_ballot.member_id" to
                    (
                        DecisionPathsPersonalData to { subject: Uuid ->
                            val (c, _) = meeting()
                            val starter = member()
                            transaction {
                                seedWrittenResolution(committeeId = c, startedBy = starter, ballots = mapOf(subject to ElectionAnswer.YES))
                            }
                            Unit
                        }
                    ),
                "meeting.proxy_admission_decided_by" to
                    (
                        GovernancePersonalData to { subject: Uuid ->
                            val (_, m) = meeting()
                            transaction { seedAdmissionDecision(meetingId = m, decidedBy = subject) }
                        }
                    ),
                "election_ballot.cast_by_member_id" to
                    (
                        ElectionPersonalData to { subject: Uuid ->
                            val (c, m) = meeting()
                            val grantor = member()
                            transaction {
                                val (motion, election) = seedOpenElection(committeeId = c, meetingId = m, submitter = grantor)
                                fx.motionIds += motion
                                seedCarriedBallot(electionId = election, voter = grantor, castBy = subject)
                            }
                            Unit
                        }
                    ),
            )

        test("the member columns of the decision-path tables are exactly the ones checked here") {
            val found =
                transaction {
                    val result = mutableListOf<String>()
                    exec(
                        """
                        SELECT LOWER(kcu.table_name) || '.' || LOWER(kcu.column_name)
                        FROM information_schema.referential_constraints rc
                        JOIN information_schema.key_column_usage kcu
                            ON kcu.constraint_name = rc.constraint_name
                        JOIN information_schema.table_constraints target
                            ON target.constraint_name = rc.unique_constraint_name
                        WHERE LOWER(target.table_name) = 'member'
                        """.trimIndent(),
                    ) { rs -> while (rs.next()) result += rs.getString(1) }
                    result
                }
            val scope =
                found.filter {
                    it.startsWith("voting_proxy.") ||
                        it.startsWith("written_resolution") ||
                        it == "meeting.proxy_admission_decided_by" ||
                        it == "election_ballot.cast_by_member_id"
                }
            scope.toSet() shouldContainExactlyInAnyOrder columns.keys
        }

        test("election ballots: the erasure counter names the same rows as the export of the person who cast for somebody else") {
            val subject = member()
            columns.getValue("election_ballot.cast_by_member_id").second(subject)
            val export = transaction { ElectionPersonalData.exportMember(subject).jsonObject }
            val exported =
                export.getValue("electionBallotsCastForOthers").jsonArray.size + export.getValue("ballotsNonSecret").jsonArray.size
            transaction { ElectionPersonalData.eraseMember(memberId = subject, mode = ErasureMode.ANONYMIZE) }
                .single { it.table == "election_ballot" }
                .rowsRetained shouldBe exported
        }

        columns.forEach { (column, spec) ->
            test("$column is exported and counted on erasure") {
                val (contributor, seed) = spec
                val subject = member()
                seed(subject)
                val exported =
                    transaction { contributor.exportMember(subject).jsonObject }
                        .values
                        .filterIsInstance<JsonArray>()
                        .sumOf { it.size }
                exported shouldBeGreaterThan 0
                transaction { contributor.eraseMember(memberId = subject, mode = ErasureMode.ANONYMIZE) }
                    .sumOf { it.rowsRetained + it.rowsAnonymized + it.rowsDeleted } shouldBeGreaterThan 0
            }
        }
    })
