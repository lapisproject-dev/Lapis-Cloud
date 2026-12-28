package network.lapis.cloud.server.backup

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.conference.NoOpSecretBallotStreamGuard
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.CommitteeMembershipTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.server.dsgvo.seedWrittenResolution
import network.lapis.cloud.server.governance.deadline.DecisionDeadlinePoller
import network.lapis.cloud.server.member.VotingRightPolicy
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.WrittenResolutionNotReachedReason
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * V1.9.405 -- an OPEN written resolution whose deadline has passed by the time the backup is restored: the first tick of the deadline
 * poller settles it from the restored answers. Written resolutions send no mail and no notification, so nothing has to be neutralised.
 */
abstract class WrittenResolutionRestoreDeadlineScenarios(
    postgres: Boolean,
) : FunSpec({
        test("the first poller tick after a restore ends an overdue written resolution without any mail or notification") {
            val source = newWaveDatabase(postgres)
            val target = newWaveDatabase(postgres)
            val admin = seedWaveAdmin(source.database)
            transaction(source.database) {
                val committee = Uuid.random()
                val at = LocalDateTime(2027, 1, 2, 9, 0)
                CommitteeTable.insert {
                    it[id] = committee
                    it[name] = "Restore-Frist"
                    it[type] = CommitteeType.WORKING_GROUP
                    it[description] = "x"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = at
                    it[writtenResolutionEnabled] = true
                }
                val voters =
                    (1..3).map { n ->
                        val id = Uuid.random()
                        MemberTable.insert {
                            it[MemberTable.id] = id
                            it[displayName] = "Frist $n"
                            it[email] = "dp-deadline-$id@example.org"
                            it[status] = MemberStatus.ACTIVE
                            it[joinedAt] = LocalDate(2020, 1, 1)
                            it[membershipTierId] = null
                        }
                        CommitteeMembershipTable.insert {
                            it[CommitteeMembershipTable.id] = Uuid.random()
                            it[role] = CommitteeRole.MEMBER
                            it[since] = LocalDate(2020, 1, 1)
                            it[until] = null
                            it[committeeId] = committee
                            it[memberId] = id
                        }
                        id
                    }
                seedWrittenResolution(
                    committeeId = committee,
                    startedBy = voters[0],
                    eligible = voters,
                    ballots = mapOf(voters[0] to ElectionAnswer.YES),
                    closesAt = LocalDateTime(2026, 2, 1, 0, 0),
                )
            }

            fun outboundRows(database: Database): Map<String, Long> =
                transaction(database) {
                    val names = mutableListOf<String>()
                    exec(
                        "SELECT LOWER(table_name) FROM information_schema.tables WHERE LOWER(table_schema) = 'public' " +
                            "AND (LOWER(table_name) LIKE '%mail%' OR LOWER(table_name) LIKE '%notice%' " +
                            "OR LOWER(table_name) LIKE '%notification%')",
                    ) { rs -> while (rs.next()) names += rs.getString(1) }
                    names
                }.associateWith { countRows(database = database, table = it) }

            DatabaseConfig.connect()
            val ambient = TransactionManager.defaultDatabase
            try {
                val bundle = exportBundle(database = source.database, actor = admin)
                restoreService(database = target.database).restore(actor = admin, bundleFile = bundle)
                val before = outboundRows(target.database)
                before.keys.shouldNotBeEmpty()

                TransactionManager.defaultDatabase = target.database
                DecisionDeadlinePoller(votingRightPolicy = VotingRightPolicy.LEGACY, streamGuard = NoOpSecretBallotStreamGuard).tick()

                transaction(target.database) {
                    val row = WrittenResolutionTable.selectAll().single()
                    row[WrittenResolutionTable.status] shouldBe WrittenResolutionStatus.NOT_REACHED
                    row[WrittenResolutionTable.notReachedReason] shouldBe WrittenResolutionNotReachedReason.DEADLINE_MISSING_VOTES
                    row[WrittenResolutionTable.votesYes] shouldBe 1
                    row[WrittenResolutionTable.votesMissing] shouldBe 2
                }
                outboundRows(target.database) shouldBe before
            } finally {
                TransactionManager.defaultDatabase = ambient
                source.close()
                target.close()
            }
        }
    })
