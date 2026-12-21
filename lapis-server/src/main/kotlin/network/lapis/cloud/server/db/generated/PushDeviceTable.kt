// Hand-written, mirroring the generated-file convention every other db/generated table in this
// package establishes -- kept in sync with 87-push.kuml.kts by the schema drift test. Welle V1.9.379 "Push-Kern".

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object PushDeviceTable : Table("push_device") {
    public val id: Column<Uuid> = uuid("id")
    public val memberId: Column<Uuid> = reference("member_id", MemberTable.id)

    // No foreign key on purpose (V195): purging expired sessions must never be blocked.
    public val sessionId: Column<Uuid> = uuid("session_id")
    public val channel: Column<String> = varchar("channel", 8)
    public val label: Column<String> = varchar("label", 10)

    // SecretBox value, AAD push_device:<id>:token_sealed.
    public val tokenSealed: Column<String> = varchar("token_sealed", 4096)
    public val tokenHash: Column<String> = varchar("token_hash", 64)
    public val createdAt: Column<LocalDateTime> = datetime("created_at")
    public val lastNotifiedAt: Column<LocalDateTime?> = datetime("last_notified_at").nullable()
    public val lastSuccessAt: Column<LocalDateTime?> = datetime("last_success_at").nullable()
    public val failureCount: Column<Int> = integer("failure_count").default(0)
    public val disabledAt: Column<LocalDateTime?> = datetime("disabled_at").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
