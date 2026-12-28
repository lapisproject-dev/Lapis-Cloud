package network.lapis.cloud.server.dsgvo

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.ResolutionTable
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.db.generated.WrittenResolutionBallotTable
import network.lapis.cloud.server.db.generated.WrittenResolutionEligibleVoterTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.server.governance.session.SessionFixture
import network.lapis.cloud.shared.domain.ElectionAnswer
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.VotingProxyStatus
import network.lapis.cloud.shared.domain.VotingProxyStatusReason
import network.lapis.cloud.shared.domain.WrittenResolutionStatus
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.405 -- [DecisionPathsPersonalData]: export and erasure counters name the same rows; decisions are retained unchanged. */
class DecisionPathsPersonalDataTest :
    FunSpec({
        val fx = SessionFixture()
        lateinit var members: Map<String, Uuid>
        lateinit var committee: Uuid

        beforeSpec {
            DatabaseConfig.connect()
            members =
                listOf("G", "H", "R", "S", "X").associateWith { fx.newMember(name = "DP $it").memberId }
            committee = fx.newCommittee()
            val (meeting, _) = fx.newMeeting(committee = committee)
            val (second, _) = fx.newMeeting(committee = committee)
            val g = members.getValue("G")
            val h = members.getValue("H")
            val x = members.getValue("X")
            transaction {
                seedProxy(meetingId = meeting, grantor = g, holder = h)
                seedProxy(
                    meetingId = meeting,
                    grantor = x,
                    holder = h,
                    status = VotingProxyStatus.WAITING,
                    recordedBy = members.getValue("R"),
                )
                seedProxy(
                    meetingId = second,
                    grantor = g,
                    holder = x,
                    status = VotingProxyStatus.REVOKED,
                    changedBy = members.getValue("S"),
                    reason = VotingProxyStatusReason.REVOKED_BY_RECORDER,
                )
                seedProxy(
                    meetingId = second,
                    grantor = h,
                    holder = x,
                    status = VotingProxyStatus.ENDED,
                    reason = VotingProxyStatusReason.MEETING_CLOSED,
                )
                seedWrittenResolution(
                    committeeId = committee,
                    startedBy = g,
                    eligible = listOf(g, h, x),
                    ballots = mapOf(g to ElectionAnswer.YES, x to ElectionAnswer.NO),
                    status = WrittenResolutionStatus.ADOPTED,
                )
            }
        }

        afterSpec { fx.cleanup() }

        fun exportOf(name: String): JsonObject = transaction { DecisionPathsPersonalData.exportMember(members.getValue(name)).jsonObject }

        fun proxyIdsNaming(id: Uuid): Set<String> =
            transaction {
                VotingProxyTable
                    .selectAll()
                    .where {
                        (VotingProxyTable.grantorMemberId eq id) or (VotingProxyTable.holderMemberId eq id) or
                            (VotingProxyTable.recordedBy eq id) or (VotingProxyTable.statusChangedBy eq id)
                    }.map { it[VotingProxyTable.id].toString() }
                    .toSet()
            }

        fun dump(table: Table): List<String> =
            transaction { table.selectAll().map { row -> table.columns.joinToString { "${row[it]}" } } }
                .sorted()

        test("export lists every voting_proxy row naming the member in any member column, and erasure counts the same rows") {
            listOf("G", "H", "R", "S").forEach { name ->
                val id = members.getValue(name)
                val exported =
                    exportOf(name)
                        .filterKeys { it.startsWith("votingProxies") }
                        .values
                        .flatMap { it.jsonArray }
                        .map {
                            it.jsonObject
                                .getValue("id")
                                .jsonPrimitive.content
                        }.toSet()
                val expected = proxyIdsNaming(id)
                exported shouldBe expected
                transaction { DecisionPathsPersonalData.eraseMember(memberId = id, mode = ErasureMode.ANONYMIZE) }
                    .single { it.table == "voting_proxy" }
                    .rowsRetained shouldBe expected.size
            }
        }

        test("export field snapshot: keys per array, the other side of a proxy is never named") {
            val proxyKeys = setOf("id", "meetingId", "status", "channel", "declaredAt")
            val g = exportOf("G")
            g.keys shouldBe
                setOf(
                    "votingProxiesGranted",
                    "votingProxiesHeld",
                    "votingProxiesRecorded",
                    "votingProxiesStatusChanged",
                    "writtenResolutionsStarted",
                    "writtenResolutionEligibility",
                    "writtenResolutionBallots",
                )
            g
                .getValue("votingProxiesGranted")
                .jsonArray
                .map { it.jsonObject.keys }
                .toSet() shouldBe setOf(proxyKeys)
            exportOf("H")
                .getValue("votingProxiesHeld")
                .jsonArray
                .map { it.jsonObject.keys }
                .toSet() shouldBe setOf(proxyKeys)
            exportOf("R")
                .getValue("votingProxiesRecorded")
                .jsonArray
                .map { it.jsonObject.keys }
                .toSet() shouldBe setOf(proxyKeys)
            exportOf("S")
                .getValue("votingProxiesStatusChanged")
                .jsonArray
                .map { it.jsonObject.keys }
                .toSet() shouldBe
                setOf(proxyKeys + setOf("statusReason", "statusChangedAt"))
            g
                .getValue("writtenResolutionsStarted")
                .jsonArray
                .map { it.jsonObject.keys }
                .toSet() shouldBe
                setOf(setOf("id", "title", "startedAt"))
            g
                .getValue("writtenResolutionBallots")
                .jsonArray
                .map { it.jsonObject.keys }
                .toSet() shouldBe
                setOf(setOf("writtenResolutionId", "answer", "castAt"))
            g.getValue("votingProxiesGranted").toString() shouldNotContain members.getValue("H").toString()
        }

        test("erasure retains all decision rows unchanged, counts them and keeps the recorded result") {
            val tables =
                listOf(
                    VotingProxyTable,
                    WrittenResolutionTable,
                    WrittenResolutionEligibleVoterTable,
                    WrittenResolutionBallotTable,
                    ResolutionTable,
                )
            val before = tables.associateWith { dump(it) }
            val g = members.getValue("G")
            val outcomes = transaction { DecisionPathsPersonalData.eraseMember(memberId = g, mode = ErasureMode.ANONYMIZE) }
            tables.forEach { dump(it) shouldBe before.getValue(it) }
            outcomes.associate { it.table to it.rowsRetained } shouldBe
                mapOf(
                    "voting_proxy" to proxyIdsNaming(g).size,
                    "written_resolution" to 1,
                    "written_resolution_eligible_voter" to 1,
                    "written_resolution_ballot" to 1,
                )
            outcomes.map { it.retentionReason }.toSet() shouldBe setOf("Decision record.")
            transaction {
                val row = WrittenResolutionTable.selectAll().where { WrittenResolutionTable.startedBy eq g }.single()
                row[WrittenResolutionTable.votesYes] shouldBe 1
                row[WrittenResolutionTable.votesNo] shouldBe 1
                row[WrittenResolutionTable.votesMissing] shouldBe 1
                // F2 (open): title and text of a written resolution are the text of the decision and stay verbatim.
                row[WrittenResolutionTable.title] shouldBe "Umlauf Titel"
                row[WrittenResolutionTable.text] shouldBe "Umlauf Text"
            }
        }

        test("a third-party export of the elections section never names who gave a proxy") {
            val h = members.getValue("H")
            val g = members.getValue("G")
            val (meeting, _) = fx.newMeeting(committee = committee)
            transaction {
                val (motion, election) = seedOpenElection(committeeId = committee, meetingId = meeting, submitter = members.getValue("X"))
                fx.motionIds += motion
                seedCarriedBallot(electionId = election, voter = g, castBy = h)
            }

            val own = transaction { ElectionPersonalData.exportMember(h).jsonObject }
            own.getValue("electionBallotsCastForOthers").jsonArray.size shouldBe 1
            own.toString() shouldContain g.toString()

            val json = transaction { ElectionPersonalData.exportMemberForThirdParty(h).jsonObject }
            json.containsKey("electionBallotsCastForOthers") shouldBe false
            json.getValue("electionBallotsCastForOthersCount").jsonPrimitive.content shouldBe "1"
            json.toString() shouldNotContain g.toString()
        }

        test("a third-party export holds counts only, no id and no title") {
            val g = members.getValue("G")
            val json = transaction { DecisionPathsPersonalData.exportMemberForThirdParty(g).jsonObject }
            json.getValue("contentWithheld").jsonPrimitive.content shouldBe "true"
            json.getValue("votingProxiesGrantedCount").jsonPrimitive.content shouldBe "2"
            json.getValue("votingProxiesHeldCount").jsonPrimitive.content shouldBe "0"
            json.getValue("writtenResolutionAnswerCount").jsonPrimitive.content shouldBe "1"
            json.values.none { it is JsonArray } shouldBe true
            json.toString() shouldNotContain "Umlauf"
            members.values.forEach { json.toString() shouldNotContain it.toString() }
        }
    })
