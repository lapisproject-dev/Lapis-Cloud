package network.lapis.cloud.server.accounting.receipts

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.DocumentTable
import network.lapis.cloud.server.db.generated.JournalEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.PostalDeliveryLogTable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.date
import org.jetbrains.exposed.v1.datetime.datetime
import java.math.BigDecimal
import kotlin.uuid.Uuid

// V1.9.400 (V205), hand-written.

/** Written only by [DonationReceiptRegister]. */
object DonationReceiptRegisterTable : Table("donation_receipt_register") {
    val id: Column<Uuid> = uuid("id")
    val journalEntryId: Column<Uuid> = reference("journal_entry_id", JournalEntryTable.id)
    val kind: Column<String> = varchar("kind", 10)
    val collectiveReceiptId: Column<Uuid?> = optReference("collective_receipt_id", CollectiveReceiptTable.id)
    val issuedAt: Column<LocalDateTime> = datetime("issued_at")
    val issuedBy: Column<Uuid?> = optReference("issued_by", MemberTable.id)

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

object CollectiveReceiptRunTable : Table("collective_receipt_run") {
    val id: Column<Uuid> = uuid("id")
    val calendarYear: Column<Int> = integer("calendar_year")
    val state: Column<String> = varchar("state", 16)

    /** The year while RUNNING, else NULL: at most one active run per year. */
    val activeKey: Column<String?> = varchar("active_key", 16).nullable()
    val fingerprint: Column<String> = varchar("fingerprint", 64)
    val startedBy: Column<Uuid?> = optReference("started_by", MemberTable.id)
    val startedAt: Column<LocalDateTime> = datetime("started_at")
    val finishedAt: Column<LocalDateTime?> = datetime("finished_at").nullable()
    val donorCount: Column<Int> = integer("donor_count")
    val entryCount: Column<Int> = integer("entry_count")
    val issuedCount: Column<Int> = integer("issued_count")
    val skippedCount: Column<Int> = integer("skipped_count")
    val totalAmount: Column<BigDecimal> = decimal("total_amount", 19, 2)
    val clientRequestId: Column<Uuid?> = uuid("client_request_id").nullable()
    val version: Column<Int> = integer("version")

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

object CollectiveReceiptTable : Table("collective_receipt") {
    val id: Column<Uuid> = uuid("id")
    val runId: Column<Uuid> = reference("run_id", CollectiveReceiptRunTable.id)
    val calendarYear: Column<Int> = integer("calendar_year")
    val donorMemberId: Column<Uuid> = reference("donor_member_id", MemberTable.id)
    val state: Column<String> = varchar("state", 16)
    val skipReason: Column<String?> = varchar("skip_reason", 24).nullable()
    val legacyWarning: Column<Boolean> = bool("legacy_warning")
    val legacyDecision: Column<String?> = varchar("legacy_decision", 8).nullable()
    val documentId: Column<Uuid?> = optReference("document_id", DocumentTable.id)
    val issuedAt: Column<LocalDateTime?> = datetime("issued_at").nullable()
    val totalAmount: Column<BigDecimal> = decimal("total_amount", 19, 2)
    val entryCount: Column<Int> = integer("entry_count")
    val mailQueuedAt: Column<LocalDateTime?> = datetime("mail_queued_at").nullable()
    val postalDeliveryLogId: Column<Uuid?> = optReference("postal_delivery_log_id", PostalDeliveryLogTable.id)
    val postalDispatchStartedAt: Column<LocalDateTime?> = datetime("postal_dispatch_started_at").nullable()
    val version: Column<Int> = integer("version")

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

/** The frozen donations of one receipt. */
object CollectiveReceiptEntryTable : Table("collective_receipt_entry") {
    val id: Column<Uuid> = uuid("id")
    val collectiveReceiptId: Column<Uuid> = reference("collective_receipt_id", CollectiveReceiptTable.id)
    val journalEntryId: Column<Uuid> = reference("journal_entry_id", JournalEntryTable.id)
    val entryDate: Column<LocalDate> = date("entry_date")
    val amount: Column<BigDecimal> = decimal("amount", 19, 2)

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
