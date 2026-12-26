// Hand-written, mirroring the generated-file convention of db/generated -- kept in sync with 90-notifications.kuml.kts by the schema drift
// test. Welle V1.9.396 (V200).

package network.lapis.cloud.server.db.generated

import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

public object NoticeDeliveryTable : Table("notice_delivery") {
    public val id: Column<Uuid> = uuid("id")
    public val kind: Column<String> = varchar("kind", 20)
    public val decisionKind: Column<String?> = varchar("decision_kind", 9).nullable()
    public val refId: Column<Uuid> = uuid("ref_id")
    public val refSlot: Column<String> = varchar("ref_slot", 40)
    public val memberId: Column<Uuid?> = optReference("member_id", MemberTable.id)
    public val eventRegistrationId: Column<Uuid?> = optReference("event_registration_id", EventRegistrationTable.id)
    public val recipientKey: Column<String> = varchar("recipient_key", 48)
    public val status: Column<String> = varchar("status", 11)
    public val attemptCount: Column<Int> = integer("attempt_count").default(0)
    public val nextAttemptAt: Column<LocalDateTime?> = datetime("next_attempt_at").nullable()
    public val claimedAt: Column<LocalDateTime?> = datetime("claimed_at").nullable()
    public val createdAt: Column<LocalDateTime> = datetime("created_at")
    public val finishedAt: Column<LocalDateTime?> = datetime("finished_at").nullable()
    public val errorClass: Column<String?> = varchar("error_class", 24).nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
