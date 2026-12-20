package network.lapis.cloud.server.governance.invitation

import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.shared.domain.InvitationConsentGap
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingInvitationDeliveryStatus
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchKind
import network.lapis.cloud.shared.domain.MeetingInvitationDispatchStatus
import network.lapis.cloud.shared.domain.MeetingInvitationErrorClass
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.datetime
import kotlin.uuid.Uuid

/**
 * V1.9.374 (V190) -- one send job per Sitzung with the FROZEN subject/body and a snapshot of what was announced. Hand-written (not part of the
 * generated model): the constraints (slots, CHECKs) live in the migration. `activeSlot` / `initialSlot` are nullable UNIQUE columns standing in
 * for partial indexes: at most one active (QUEUED/SENDING) dispatch and at most one INITIAL dispatch per meeting.
 */
object MeetingInvitationDispatchTable : Table("meeting_invitation_dispatch") {
    val id: Column<Uuid> = uuid("id")
    val meetingId: Column<Uuid> = reference("meeting_id", MeetingTable.id)
    val kind: Column<MeetingInvitationDispatchKind> = enumerationByName("kind", 7)
    val status: Column<MeetingInvitationDispatchStatus> = enumerationByName("status", 7)
    val activeSlot: Column<Uuid?> = uuid("active_slot").nullable()
    val initialSlot: Column<Uuid?> = uuid("initial_slot").nullable()
    val clientRequestId: Column<Uuid> = uuid("client_request_id")
    val previewHash: Column<String> = varchar("preview_hash", 64)
    val subject: Column<String> = varchar("subject", 160)
    val bodyText: Column<String> = text("body_text")
    val snapshotTitle: Column<String> = varchar("snapshot_title", 300)
    val snapshotScheduledAt: Column<LocalDateTime> = datetime("snapshot_scheduled_at")
    val snapshotLocation: Column<String?> = varchar("snapshot_location", 300).nullable()
    val snapshotFormat: Column<MeetingFormat> = enumerationByName("snapshot_format", 9)
    val snapshotAgendaHash: Column<String> = varchar("snapshot_agenda_hash", 64)
    val changedFields: Column<String?> = varchar("changed_fields", 60).nullable()

    /** V1.9.375 -- the quorum-relief sentence is part of the frozen snapshot. */
    val snapshotQuorumRelief: Column<Boolean> = bool("snapshot_quorum_relief").default(false)
    val recipientCount: Column<Int> = integer("recipient_count")
    val skippedNoAddress: Column<Int> = integer("skipped_no_address")
    val unverifiedCount: Column<Int> = integer("unverified_count")
    val createdBy: Column<Uuid?> = optReference("created_by", MemberTable.id)
    val automatic: Column<Boolean> = bool("automatic").default(false)
    val createdAt: Column<LocalDateTime> = datetime("created_at")
    val startedAt: Column<LocalDateTime?> = datetime("started_at").nullable()
    val finishedAt: Column<LocalDateTime?> = datetime("finished_at").nullable()

    /** V1.9.378 (V194) -- was a consent required when this dispatch was created; the worker checks this OR the current switch. */
    val consentRequired: Column<Boolean> = bool("consent_required").default(false)

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}

/** One row per recipient. No address is stored: the worker reads it from the member at send time. */
object MeetingInvitationDeliveryTable : Table("meeting_invitation_delivery") {
    val id: Column<Uuid> = uuid("id")
    val dispatchId: Column<Uuid> = reference("dispatch_id", MeetingInvitationDispatchTable.id)
    val memberId: Column<Uuid> = reference("member_id", MemberTable.id)
    val status: Column<MeetingInvitationDeliveryStatus> = enumerationByName("status", 18)
    val unverified: Column<Boolean> = bool("unverified").default(false)
    val attemptCount: Column<Int> = integer("attempt_count").default(0)
    val nextAttemptAt: Column<LocalDateTime?> = datetime("next_attempt_at").nullable()
    val claimedAt: Column<LocalDateTime?> = datetime("claimed_at").nullable()
    val sentAt: Column<LocalDateTime?> = datetime("sent_at").nullable()
    val errorClass: Column<MeetingInvitationErrorClass?> = enumerationByName<MeetingInvitationErrorClass>("error_class", 24).nullable()

    /** V1.9.378 (V194) -- set exactly for [MeetingInvitationDeliveryStatus.SKIPPED_NO_CONSENT]. */
    val consentGap: Column<InvitationConsentGap?> = enumerationByName<InvitationConsentGap>("consent_gap", 20).nullable()

    override val primaryKey: PrimaryKey = PrimaryKey(id)
}
