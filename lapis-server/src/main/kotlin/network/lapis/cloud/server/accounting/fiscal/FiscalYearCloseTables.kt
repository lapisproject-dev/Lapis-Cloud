package network.lapis.cloud.server.accounting.fiscal

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MemberTable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

/** V1.9.399 (V204), hand-written. One row per calendar year that ever had a close request. */
object FiscalYearCloseTable : Table("fiscal_year_close") {
    val id: Column<Uuid> = uuid("id")
    val fiscalYear: Column<Int> = integer("fiscal_year")
    val state: Column<String> = varchar("state", 16)
    val requestedBy: Column<Uuid?> = optReference("requested_by", MemberTable.id)
    val requestedAt: Column<LocalDateTime?> = datetime("requested_at").nullable()
    val requestNote: Column<String?> = varchar("request_note", 1000).nullable()
    val requestedPostedCount: Column<Int?> = integer("requested_posted_count").nullable()
    val requestedDraftCount: Column<Int?> = integer("requested_draft_count").nullable()
    val confirmedBy: Column<Uuid?> = optReference("confirmed_by", MemberTable.id)
    val confirmedAt: Column<LocalDateTime?> = datetime("confirmed_at").nullable()
    val reopenedBy: Column<Uuid?> = optReference("reopened_by", MemberTable.id)
    val reopenedAt: Column<LocalDateTime?> = datetime("reopened_at").nullable()
    val reopenReason: Column<String?> = varchar("reopen_reason", 1000).nullable()
    val version: Column<Int> = integer("version")

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

/** V1.9.399 (V204): the history of the close workflow, append only. */
object FiscalYearCloseEventTable : Table("fiscal_year_close_event") {
    val id: Column<Uuid> = uuid("id")
    val fiscalYear: Column<Int> = integer("fiscal_year")
    val event: Column<String> = varchar("event", 16)
    val actorMemberId: Column<Uuid?> = optReference("actor_member_id", MemberTable.id)
    val actorRole: Column<String?> = varchar("actor_role", 16).nullable()
    val occurredAt: Column<LocalDateTime> = datetime("occurred_at")
    val note: Column<String?> = varchar("note", 1000).nullable()
    val postedCount: Column<Int?> = integer("posted_count").nullable()
    val draftCount: Column<Int?> = integer("draft_count").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
