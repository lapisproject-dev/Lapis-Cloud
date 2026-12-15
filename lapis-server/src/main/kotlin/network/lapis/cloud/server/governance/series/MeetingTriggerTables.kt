package network.lapis.cloud.server.governance.series

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingSeriesTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.shared.domain.MinorityRequestStatus
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.date
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

/**
 * V1.9.375 (V191__meeting_series_triggers.sql): a minority request to convene a Sitzung. `openSlot` (committee id + creator, nullable UNIQUE)
 * stands in for the partial index "one OPEN request per member and committee". `fulfilledMeetingId` has no foreign key (meeting cycle).
 */
object MeetingMinorityRequestTable : Table("meeting_minority_request") {
    val id: Column<Uuid> = uuid("id")
    val committeeId: Column<Uuid> = reference("committee_id", CommitteeTable.id)
    val seriesId: Column<Uuid> = reference("series_id", MeetingSeriesTable.id)
    val title: Column<String> = varchar("title", 300)
    val reason: Column<String?> = varchar("reason", 2000).nullable()
    val status: Column<MinorityRequestStatus> = enumerationByName("status", 10)
    val openSlot: Column<String?> = varchar("open_slot", 80).nullable()
    val requiredCount: Column<Int> = integer("required_count")
    val electorateCount: Column<Int> = integer("electorate_count")
    val createdBy: Column<Uuid?> = optReference("created_by", MemberTable.id)
    val createdAt: Column<LocalDateTime> = datetime("created_at")
    val expiresOn: Column<LocalDate> = date("expires_on")
    val reachedAt: Column<LocalDateTime?> = datetime("reached_at").nullable()
    val conveneDeadline: Column<LocalDate?> = date("convene_deadline").nullable()
    val reminderSentAt: Column<LocalDateTime?> = datetime("reminder_sent_at").nullable()
    val fulfilledMeetingId: Column<Uuid?> = uuid("fulfilled_meeting_id").nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

/** V1.9.375: one support per member and request; `memberId` becomes NULL on GDPR erasure (NULLs do not collide). */
object MeetingMinoritySupportTable : Table("meeting_minority_support") {
    val id: Column<Uuid> = uuid("id")
    val requestId: Column<Uuid> = reference("request_id", MeetingMinorityRequestTable.id)
    val memberId: Column<Uuid?> = optReference("member_id", MemberTable.id)
    val createdAt: Column<LocalDateTime> = datetime("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

/** V1.9.375: marks that the term-election preparation for (series, term end) was handled; `agendaItemId` is a tombstone without foreign key. */
object MeetingSeriesTermNoticeTable : Table("meeting_series_term_notice") {
    val id: Column<Uuid> = uuid("id")
    val seriesId: Column<Uuid> = reference("series_id", MeetingSeriesTable.id)
    val termEnd: Column<LocalDate> = date("term_end")
    val agendaItemId: Column<Uuid?> = uuid("agenda_item_id").nullable()
    val reminderSentAt: Column<LocalDateTime?> = datetime("reminder_sent_at").nullable()
    val createdAt: Column<LocalDateTime> = datetime("created_at")

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
