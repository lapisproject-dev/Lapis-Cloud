package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import network.lapis.cloud.server.governance.series.MeetingMinorityRequestTable
import network.lapis.cloud.server.governance.series.MeetingMinoritySupportTable
import network.lapis.cloud.shared.domain.ErasureMode
import network.lapis.cloud.shared.domain.MinorityRequestStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

/**
 * V1.9.375 -- owns [MeetingMinorityRequestTable] (`created_by`) and [MeetingMinoritySupportTable] (`member_id`).
 *
 * Export: the requests a member created (including the free-text reason, which is the member's own) and the supports a member gave.
 * Erasure: the links are cut (`created_by` / `member_id` become NULL, the free-text `reason` of the member's own requests is cleared, and the
 * `open_slot` of an OPEN request -- which embeds the creator's id -- is replaced by a random non-personal slot); the rows stay
 * as the committee's record that a minority request existed and how many supports it reached. NULL member ids do not collide on the UNIQUE
 * constraint. The request's counters (`required_count`, `electorate_count`) are untouched.
 */
object MeetingMinorityPersonalData : MemberPersonalDataContributor {
    override val sectionKey = "meetingMinorityRequests"
    override val displayName = "Minderheitsverlangen"
    override val coveredTables = setOf(MeetingMinorityRequestTable, MeetingMinoritySupportTable)

    override fun exportMember(memberId: Uuid) =
        buildJsonObject {
            putJsonArray("createdRequests") {
                MeetingMinorityRequestTable.selectAll().where { MeetingMinorityRequestTable.createdBy eq memberId }.forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[MeetingMinorityRequestTable.id].toString())
                            put("committeeId", row[MeetingMinorityRequestTable.committeeId].toString())
                            put("title", row[MeetingMinorityRequestTable.title])
                            put("reason", row[MeetingMinorityRequestTable.reason])
                            put("status", row[MeetingMinorityRequestTable.status].name)
                            put("createdAt", row[MeetingMinorityRequestTable.createdAt].toString())
                        },
                    )
                }
            }
            putJsonArray("supports") {
                MeetingMinoritySupportTable.selectAll().where { MeetingMinoritySupportTable.memberId eq memberId }.forEach { row ->
                    add(
                        buildJsonObject {
                            put("id", row[MeetingMinoritySupportTable.id].toString())
                            put("requestId", row[MeetingMinoritySupportTable.requestId].toString())
                            put("createdAt", row[MeetingMinoritySupportTable.createdAt].toString())
                        },
                    )
                }
            }
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val requestCount =
            MeetingMinorityRequestTable
                .selectAll()
                .where { MeetingMinorityRequestTable.createdBy eq memberId }
                .count()
                .toInt()
        // `open_slot` of an OPEN request is "<committee>:<creator>" -- the creator's id in plain text, i.e. the very link being cut. It cannot be
        // NULL while the request is OPEN (chk_mmr_open_slot) and the request must survive (others may have supported it), so it is replaced by a
        // non-personal stand-in of the same shape: still unique, still one OPEN slot, no member id.
        MeetingMinorityRequestTable
            .select(MeetingMinorityRequestTable.id, MeetingMinorityRequestTable.committeeId)
            .where {
                (MeetingMinorityRequestTable.createdBy eq memberId) and
                    (MeetingMinorityRequestTable.status eq MinorityRequestStatus.OPEN)
            }.toList()
            .forEach { open ->
                MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.id eq open[MeetingMinorityRequestTable.id] }) {
                    it[openSlot] = "${open[MeetingMinorityRequestTable.committeeId]}:${Uuid.random()}"
                }
            }
        MeetingMinorityRequestTable.update({ MeetingMinorityRequestTable.createdBy eq memberId }) {
            it[createdBy] = null
            it[reason] = null
        }
        val supportCount =
            MeetingMinoritySupportTable
                .selectAll()
                .where { MeetingMinoritySupportTable.memberId eq memberId }
                .count()
                .toInt()
        MeetingMinoritySupportTable.update({ MeetingMinoritySupportTable.memberId eq memberId }) {
            it[MeetingMinoritySupportTable.memberId] =
                null
        }
        return listOf(
            TableErasureOutcome(table = "meeting_minority_request", rowsAnonymized = requestCount),
            TableErasureOutcome(table = "meeting_minority_support", rowsAnonymized = supportCount),
        )
    }
}
