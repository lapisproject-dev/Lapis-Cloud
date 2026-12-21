// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes -- kept in sync with 87-push.kuml.kts by the schema drift test. Welle V1.9.379 "Push-Kern".

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object PushOutboxTable : Table("push_outbox") {
    public val id: Column<Uuid> = uuid("id")
    public val deviceId: Column<Uuid> = reference("device_id", PushDeviceTable.id)
    public val createdAt: Column<LocalDateTime> = datetime("created_at")
    public val attempts: Column<Int> = integer("attempts").default(0)
    public val nextAttemptAt: Column<LocalDateTime> = datetime("next_attempt_at")
    public val status: Column<String> = varchar("status", 8)
    public val claimedAt: Column<LocalDateTime?> = datetime("claimed_at").nullable()
    public val rearm: Column<Boolean> = bool("rearm").default(false)

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
