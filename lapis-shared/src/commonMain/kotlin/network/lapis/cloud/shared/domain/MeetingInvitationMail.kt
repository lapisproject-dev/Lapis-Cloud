package network.lapis.cloud.shared.domain

import kotlinx.serialization.Serializable

/** V1.9.374 -- the kind of a Sitzung invitation mail dispatch: the first invitation of a Sitzung or a later notice of a change. */
enum class MeetingInvitationDispatchKind { INITIAL, UPDATE }

/** V1.9.374 -- lifecycle of a dispatch: queued, being sent by the worker, finished (the worker clears the active slot on DONE). */
enum class MeetingInvitationDispatchStatus { QUEUED, SENDING, DONE }

/** V1.9.374 -- the state of the mail to ONE recipient. SENT means "handed to the durable mail outbox", not "read by the recipient". */
enum class MeetingInvitationDeliveryStatus {
    PENDING,
    SENT,
    FAILED,
    SKIPPED_NO_ADDRESS,
    SKIPPED_INELIGIBLE,
    INTERRUPTED,
    CANCELLED,
}

/** V1.9.374 -- why a delivery did not end in SENT. */
enum class MeetingInvitationErrorClass { TRANSIENT_EXHAUSTED, PERMANENT, DELIVERY_UNCERTAIN, INVALID_ADDRESS, INTERRUPTED }

/** V1.9.374 -- the instance switch of the invitation mail plus whether the statute acknowledgement exists. */
@Serializable
data class MeetingInvitationMailSwitchDto(
    val enabled: Boolean,
    val statuteAcknowledged: Boolean,
)

/**
 * V1.9.374 -- what a dispatch would send right now. [previewHash] binds the dispatch to exactly this text and this audience: the server recomputes
 * it inside the dispatch transaction and refuses a stale preview.
 */
@Serializable
data class MeetingInvitationPreviewDto(
    val meetingId: String,
    val kind: MeetingInvitationDispatchKind,
    val subject: String,
    val bodyText: String,
    val recipientCount: Int,
    val skippedNoAddress: Int,
    val unverifiedCount: Int,
    val changedFields: List<String>,
    val previewHash: String,
)

@Serializable
data class MeetingInvitationDispatchInput(
    val meetingId: String,
    /** Client-generated UUID: a retry of the same click (same value) returns the same dispatch instead of mailing twice. */
    val clientRequestId: String,
    val previewHash: String,
)

@Serializable
data class MeetingInvitationDispatchDto(
    val id: String,
    val meetingId: String,
    val kind: MeetingInvitationDispatchKind,
    val status: MeetingInvitationDispatchStatus,
    val subject: String,
    val recipientCount: Int,
    val skippedNoAddress: Int,
    val unverifiedCount: Int,
    val pendingCount: Int,
    val sentCount: Int,
    val failedCount: Int,
    /** V1.9.376 -- dispatched by the series poller (no member behind it). */
    val automatic: Boolean = false,
)

enum class MeetingInvitationAuditKind { DISPATCHED, FINISHED }

/** V1.9.374 -- snapshot of an [AuditEntityType.MEETING_INVITATION] entry. Ids, enums and counts only: never a subject, an address or a name. */
@Serializable
data class MeetingInvitationAuditSnapshot(
    val kind: MeetingInvitationAuditKind,
    val meetingId: String? = null,
    val dispatchId: String? = null,
    val dispatchKind: MeetingInvitationDispatchKind? = null,
    val recipientCount: Int? = null,
    val skippedNoAddress: Int? = null,
    val sentCount: Int? = null,
    val failedCount: Int? = null,
    /** V1.9.376 -- `true` = dispatched by the system (no actor). */
    val automatic: Boolean? = null,
)
