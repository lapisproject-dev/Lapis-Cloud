package network.lapis.cloud.server.accounting.journal

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

/** V1.9.399 (V203), hand-written. Which entry reverses which. Written together with the reversal entry, never updated. */
object JournalEntryReversalTable : Table("journal_entry_reversal") {
    val reversalEntryId: Column<Uuid> = reference("reversal_entry_id", JournalEntryTable.id)
    val reversedEntryId: Column<Uuid> = reference("reversed_entry_id", JournalEntryTable.id)
    val reason: Column<String?> = varchar("reason", 1000).nullable()
    val createdBy: Column<Uuid?> = optReference("created_by", MemberTable.id)
    val createdAt: Column<LocalDateTime> = datetime("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(reversalEntryId)
}
