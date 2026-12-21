package network.lapis.cloud.server.dsgvo

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import network.lapis.cloud.server.db.generated.PushDeviceTable
import network.lapis.cloud.server.db.generated.PushOutboxTable
import network.lapis.cloud.server.push.PushDeviceStore
import network.lapis.cloud.shared.domain.ErasureMode
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.uuid.Uuid

/**
 * V1.9.379 -- the member's registered push devices and their open notifications. No retention duty: deleted in every [ErasureMode]. The
 * export names neither the (sealed) token nor its hash nor the session.
 */
object PushDevicePersonalData : MemberPersonalDataContributor {
    override val sectionKey = "pushDevices"
    override val displayName = "Push-Geräte"
    override val coveredTables = setOf(PushDeviceTable, PushOutboxTable)

    override fun exportMember(memberId: Uuid) =
        buildJsonArray {
            PushDeviceTable
                .selectAll()
                .where { PushDeviceTable.memberId eq memberId }
                .forEach { row ->
                    add(
                        buildJsonObject {
                            put("channel", row[PushDeviceTable.channel])
                            put("label", row[PushDeviceTable.label])
                            put("createdAt", row[PushDeviceTable.createdAt].toString())
                            put("lastSuccessAt", row[PushDeviceTable.lastSuccessAt]?.toString())
                            put("disabledAt", row[PushDeviceTable.disabledAt]?.toString())
                        },
                    )
                }
        }

    override fun eraseMember(
        memberId: Uuid,
        mode: ErasureMode,
    ): List<TableErasureOutcome> {
        val (outbox, devices) = PushDeviceStore.deleteForMemberInTx(memberId)
        return listOf(
            TableErasureOutcome(table = "push_outbox", rowsDeleted = outbox),
            TableErasureOutcome(table = "push_device", rowsDeleted = devices),
        )
    }
}
