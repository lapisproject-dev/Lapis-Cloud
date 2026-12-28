package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.db.generated.VotingProxyTable
import network.lapis.cloud.server.db.generated.WrittenResolutionBallotTable
import network.lapis.cloud.server.db.generated.WrittenResolutionEligibleVoterTable
import network.lapis.cloud.server.db.generated.WrittenResolutionTable
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.402 -- voting proxies and written resolutions. Retain-with-reason, like attendance: they are the record of how a decision came
 * about; the member row they point to is pseudonymised by [FoundationPersonalData]. No free text belongs to these tables except the
 * title and text of a written resolution, which are the text of the decision itself. The export holds the person's own data only, never
 * who the other side of a proxy was beyond its id.
 */
object DecisionPathsPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "decisionPaths"
    override val displayName = "Voting proxies and written resolutions"
    override val coveredTables =
        setOf(VotingProxyTable, WrittenResolutionTable, WrittenResolutionEligibleVoterTable, WrittenResolutionBallotTable)

    override fun exportMember(memberId: Uuid) =
        buildJsonObject {
            fun proxies(
                name: String,
                condition: org.jetbrains.exposed.v1.core.Op<Boolean>,
            ) = putJsonArray(name) {
                VotingProxyTable.selectAll().where { condition }.forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[VotingProxyTable.id].toString())
                            put("meetingId", row[VotingProxyTable.meetingId].toString())
                            put("status", row[VotingProxyTable.status].name)
                            put("channel", row[VotingProxyTable.channel].name)
                            put("declaredAt", row[VotingProxyTable.declaredAt].toString())
                        },
                    )
                }
            }
            proxies("votingProxiesGranted", VotingProxyTable.grantorMemberId eq memberId)
            proxies("votingProxiesHeld", VotingProxyTable.holderMemberId eq memberId)
            proxies("votingProxiesRecorded", VotingProxyTable.recordedBy eq memberId)
            // V1.9.405 -- own action, own date: a proxy whose status this person set last (declared, revoked or decided on) names them (Art. 15).
            putJsonArray("votingProxiesStatusChanged") {
                VotingProxyTable.selectAll().where { VotingProxyTable.statusChangedBy eq memberId }.forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[VotingProxyTable.id].toString())
                            put("meetingId", row[VotingProxyTable.meetingId].toString())
                            put("status", row[VotingProxyTable.status].name)
                            put("channel", row[VotingProxyTable.channel].name)
                            put("declaredAt", row[VotingProxyTable.declaredAt].toString())
                            put("statusReason", row[VotingProxyTable.statusReason]?.name)
                            put("statusChangedAt", row[VotingProxyTable.statusChangedAt].toString())
                        },
                    )
                }
            }
            putJsonArray("writtenResolutionsStarted") {
                WrittenResolutionTable.selectAll().where { WrittenResolutionTable.startedBy eq memberId }.forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[WrittenResolutionTable.id].toString())
                            put("title", row[WrittenResolutionTable.title])
                            put("startedAt", row[WrittenResolutionTable.startedAt].toString())
                        },
                    )
                }
            }
            putJsonArray("writtenResolutionEligibility") {
                WrittenResolutionEligibleVoterTable
                    .selectAll()
                    .where { WrittenResolutionEligibleVoterTable.memberId eq memberId }
                    .forEach { row ->
                        add(
                            buildJsonObject {
                                put("writtenResolutionId", row[WrittenResolutionEligibleVoterTable.writtenResolutionId].toString())
                            },
                        )
                    }
            }
            putJsonArray("writtenResolutionBallots") {
                WrittenResolutionBallotTable.selectAll().where { WrittenResolutionBallotTable.memberId eq memberId }.forEach { row ->
                    add(
                        buildJsonObject {
                            put("writtenResolutionId", row[WrittenResolutionBallotTable.writtenResolutionId].toString())
                            put("answer", row[WrittenResolutionBallotTable.answer].name)
                            put("castAt", row[WrittenResolutionBallotTable.castAt].toString())
                        },
                    )
                }
            }
        }

    /** Third-party access: counts only -- a proxy names another member and a written-resolution answer is a vote. */
    override fun exportMemberForThirdParty(memberId: Uuid) =
        buildJsonObject {
            put("contentWithheld", true)
            put("votingProxiesGrantedCount", VotingProxyTable.selectAll().where { VotingProxyTable.grantorMemberId eq memberId }.count())
            put("votingProxiesHeldCount", VotingProxyTable.selectAll().where { VotingProxyTable.holderMemberId eq memberId }.count())
            put(
                "writtenResolutionAnswerCount",
                WrittenResolutionBallotTable.selectAll().where { WrittenResolutionBallotTable.memberId eq memberId }.count(),
            )
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        // Terse on purpose: all outcomes of all contributors share one VARCHAR(4000).
        fun kept(
            table: String,
            rows: Long,
        ) = TableErasureOutcome(table = table, rowsRetained = rows.toInt(), retentionReason = "Decision record.")
        return listOf(
            kept(
                "voting_proxy",
                VotingProxyTable
                    .selectAll()
                    .where {
                        (VotingProxyTable.grantorMemberId eq memberId) or
                            (VotingProxyTable.holderMemberId eq memberId) or
                            (VotingProxyTable.recordedBy eq memberId) or
                            (VotingProxyTable.statusChangedBy eq memberId)
                    }.count(),
            ),
            kept("written_resolution", WrittenResolutionTable.selectAll().where { WrittenResolutionTable.startedBy eq memberId }.count()),
            kept(
                "written_resolution_eligible_voter",
                WrittenResolutionEligibleVoterTable
                    .selectAll()
                    .where {
                        WrittenResolutionEligibleVoterTable.memberId eq memberId
                    }.count(),
            ),
            kept(
                "written_resolution_ballot",
                WrittenResolutionBallotTable.selectAll().where { WrittenResolutionBallotTable.memberId eq memberId }.count(),
            ),
        )
    }
}
