package network.lapis.cloud.server.backup

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.ElectionBallotTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.db.generated.WrittenResolutionBallotTable
import network.lapis.cloud.server.db.generated.WrittenResolutionEligibleVoterTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.server.dsgvo.seedCarriedBallot
import network.lapis.cloud.server.dsgvo.seedOpenElection
import network.lapis.cloud.server.dsgvo.seedProxy
import network.lapis.cloud.server.dsgvo.seedWrittenResolution
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.ProxyAdmissionDecision
import network.lapis.cloud.shared.domain.ProxyAdmissionMode
import network.lapis.cloud.shared.domain.ResolutionMode
import network.lapis.cloud.shared.domain.ResolutionStatus
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import network.lapis.cloud.shared.domain.WrittenResolutionMajority
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionRule
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/** V1.9.405 -- the V207/V208 tables and columns travel through the whole-organisation backup and keep their constraints afterwards. */
class DecisionPathsBackupTest :
    FunSpec({
        val tables: List<Table> =
            listOf(
                CommitteeTable,
                MeetingTable,
                VotingProxyTable,
                WrittenResolutionTable,
                WrittenResolutionEligibleVoterTable,
                WrittenResolutionBallotTable,
                ResolutionTable,
                ElectionBallotTable,
            )

        fun dump(
            database: Database,
            table: Table,
        ): List<String> =
            transaction(database) {
                table.selectAll().map { row -> table.columns.joinToString { "${it.name}=${row[it]}" } }
            }.sorted()

        test("decision-path rows round-trip through export and restore and the constraints still hold") {
            val source = newWaveDatabase(postgres = false)
            val target = newWaveDatabase(postgres = false)
            val admin = seedWaveAdmin(source.database)
            val committee = Uuid.random()
            val admitted = Uuid.random()
            val refused = Uuid.random()
            val meetingResolution = Uuid.random()
            val at = LocalDateTime(2027, 1, 2, 9, 0)
            lateinit var openProxyMeeting: Pair<Uuid, Uuid>

            transaction(source.database) {
                val members =
                    (1..8).map { n ->
                        val id = Uuid.random()
                        MemberTable.insert {
                            it[MemberTable.id] = id
                            it[displayName] = "Backup $n"
                            it[email] = "dp-backup-$n@example.org"
                            it[status] = MemberStatus.ACTIVE
                            it[joinedAt] = LocalDate(2027, 1, 1)
                            it[membershipTierId] = null
                        }
                        id
                    }
                CommitteeTable.insert {
                    it[id] = committee
                    it[name] = "DP-Backup-Gremium"
                    it[type] = CommitteeType.WORKING_GROUP
                    it[description] = "x"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = at
                    it[proxyEnabled] = true
                    it[proxyMaxPerHolder] = 3
                    it[proxyAdmission] = ProxyAdmissionMode.ALL_MEETINGS
                    it[writtenResolutionEnabled] = true
                    it[writtenResolutionDefaultRule] = WrittenResolutionRule.ALL_VOTE_MAJORITY
                    it[writtenResolutionDefaultMajority] = WrittenResolutionMajority.TWO_THIRDS
                }
                listOf(admitted, refused).forEach { id ->
                    MeetingTable.insert {
                        it[MeetingTable.id] = id
                        it[committeeId] = committee
                        it[title] = "Sitzung"
                        it[scheduledAt] = at
                        it[location] = null
                        it[format] = MeetingFormat.IN_PERSON
                        it[status] = MeetingStatus.HELD
                        it[calledBy] = null
                        it[calledAt] = null
                        it[chairMemberId] = null
                        it[minuteTakerMemberId] = null
                        it[protocolDocumentId] = null
                        it[createdAt] = at
                    }
                }
                ResolutionTable.insert {
                    it[id] = meetingResolution
                    it[number] = "DP-BACKUP-1"
                    it[title] = "Zulassung"
                    it[text] = "Zulassung"
                    it[votesYes] = 3
                    it[votesNo] = 0
                    it[votesAbstain] = 0
                    it[quorumMet] = true
                    it[status] = ResolutionStatus.ADOPTED
                    it[decidedAt] = at
                    it[recordedBy] = admin.memberId
                    it[resolutionMode] = ResolutionMode.COMMITTEE_QUORUM
                    it[meetingId] = admitted
                }
                MeetingTable.update({ MeetingTable.id eq admitted }) {
                    it[proxyAdmissionDecision] = ProxyAdmissionDecision.ADMITTED
                    it[proxyAdmissionMax] = 2
                    it[proxyAdmissionResolutionId] = meetingResolution
                    it[proxyAdmissionDecidedAt] = at
                    it[proxyAdmissionDecidedBy] = admin.memberId
                }
                MeetingTable.update({ MeetingTable.id eq refused }) {
                    it[proxyAdmissionDecision] = ProxyAdmissionDecision.NOT_ADMITTED
                    it[proxyAdmissionWithoutResolution] = true
                    it[proxyAdmissionDecidedAt] = at
                    it[proxyAdmissionDecidedBy] = admin.memberId
                }
                // every status, every reason, both channels
                seedProxy(meetingId = admitted, grantor = members[0], holder = members[1])
                seedProxy(
                    meetingId = admitted,
                    grantor = members[2],
                    holder = members[1],
                    status = VotingProxyStatus.WAITING,
                    recordedBy = admin.memberId,
                )
                listOf(
                    VotingProxyStatus.NOT_ADMITTED to VotingProxyStatusReason.MAX_LOWERED,
                    VotingProxyStatus.NOT_ADMITTED to VotingProxyStatusReason.NOT_ADMITTED_BY_BODY,
                    VotingProxyStatus.NOT_ADMITTED to VotingProxyStatusReason.NO_DECISION_BEFORE_FIRST_VOTE,
                    VotingProxyStatus.ENDED to VotingProxyStatusReason.MEETING_CANCELLED,
                    VotingProxyStatus.ENDED to VotingProxyStatusReason.MEETING_CLOSED,
                    VotingProxyStatus.REVOKED to VotingProxyStatusReason.REVOKED_BY_GRANTOR,
                    VotingProxyStatus.REVOKED to VotingProxyStatusReason.REVOKED_BY_RECORDER,
                ).forEachIndexed { index, (status, reason) ->
                    seedProxy(
                        meetingId = refused,
                        grantor = members[index % 4],
                        holder = members[4 + index % 4],
                        status = status,
                        changedBy = admin.memberId,
                        reason = reason,
                    )
                }
                openProxyMeeting = admitted to members[0]
                val voters = members.take(3)
                seedWrittenResolution(committeeId = committee, startedBy = members[0], eligible = voters)
                seedWrittenResolution(
                    committeeId = committee,
                    startedBy = members[0],
                    eligible = voters,
                    ballots = voters.associateWith { ElectionAnswer.YES },
                    status = WrittenResolutionStatus.ADOPTED,
                )
                seedWrittenResolution(
                    committeeId = committee,
                    startedBy = members[0],
                    eligible = voters,
                    ballots = mapOf(voters[0] to ElectionAnswer.NO),
                    status = WrittenResolutionStatus.REJECTED,
                )
                seedWrittenResolution(
                    committeeId = committee,
                    startedBy = members[0],
                    eligible = voters,
                    status = WrittenResolutionStatus.NOT_REACHED,
                    reason = WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES,
                )
                val (_, election) = seedOpenElection(committeeId = committee, meetingId = admitted, submitter = members[0])
                seedCarriedBallot(electionId = election, voter = members[0], castBy = members[1])
            }

            try {
                val bundle = exportBundle(database = source.database, actor = admin)
                restoreService(database = target.database).restore(actor = admin, bundleFile = bundle)

                tables.forEach { table -> dump(target.database, table) shouldBe dump(source.database, table) }
                transaction(target.database) {
                    // written_resolution <-> resolution is only half a foreign key: the join is one-to-one after the restore
                    val written =
                        WrittenResolutionTable
                            .selectAll()
                            .toList()
                            .mapNotNull { row ->
                                row[WrittenResolutionTable.resolutionId]?.let { row[WrittenResolutionTable.id] to it }
                            }.toSet()
                    val resolutions =
                        ResolutionTable
                            .selectAll()
                            .toList()
                            .mapNotNull { row ->
                                row[ResolutionTable.writtenResolutionId]?.let { it to row[ResolutionTable.id] }
                            }.toSet()
                    written.size shouldBe 2
                    written shouldBe resolutions
                    val admission =
                        MeetingTable.selectAll().where { MeetingTable.id eq admitted }.single()[MeetingTable.proxyAdmissionResolutionId]
                    ResolutionTable
                        .selectAll()
                        .where { ResolutionTable.id eq admission!! }
                        .toList()
                        .size shouldBe 1
                }

                fun violates(
                    constraint: String,
                    statement: () -> Unit,
                ) {
                    val failure = shouldThrowAny { transaction(target.database) { statement() } }
                    failure.message!!.lowercase() shouldContain constraint
                }
                val writtenId =
                    transaction(target.database) {
                        ResolutionTable.selectAll().mapNotNull { it[ResolutionTable.writtenResolutionId] }.first()
                    }

                fun resolutionRow(
                    meeting: Uuid?,
                    written: Uuid?,
                ) {
                    ResolutionTable.insert {
                        it[id] = Uuid.random()
                        it[number] = "DP-NEG-${Uuid.random().toString().take(8)}"
                        it[title] = "x"
                        it[text] = "x"
                        it[votesYes] = 0
                        it[votesNo] = 0
                        it[votesAbstain] = 0
                        it[quorumMet] = false
                        it[status] = ResolutionStatus.ADOPTED
                        it[decidedAt] = at
                        it[recordedBy] = admin.memberId
                        it[resolutionMode] = ResolutionMode.WRITTEN_RESOLUTION
                        it[meetingId] = meeting
                        it[writtenResolutionId] = written
                    }
                }
                violates("uq_resolution_written") { resolutionRow(meeting = null, written = writtenId) }
                violates("chk_resolution_origin") { resolutionRow(meeting = null, written = null) }
                val (meeting, grantor) = openProxyMeeting
                val other = transaction(target.database) { MemberTable.selectAll().map { it[MemberTable.id] }.last { it != grantor } }
                violates("uq_voting_proxy_open_grantor") { seedProxy(meetingId = meeting, grantor = grantor, holder = other) }
                violates("chk_voting_proxy_open_key") {
                    VotingProxyTable.update({ VotingProxyTable.status eq VotingProxyStatus.ACTIVE }) { it[openGrantorKey] = null }
                }
                // nothing of the failed statements stayed
                dump(target.database, VotingProxyTable) shouldBe dump(source.database, VotingProxyTable)
                dump(target.database, ResolutionTable).filter { "DP-NEG" in it }.shouldBeEmpty()
            } finally {
                source.close()
                target.close()
            }
        }
    })
