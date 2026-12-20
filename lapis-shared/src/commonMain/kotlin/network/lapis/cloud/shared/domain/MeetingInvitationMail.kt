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

    /** V1.9.378 -- no valid consent in e-mail invitations; no mail was handed to the sender. */
    SKIPPED_NO_CONSENT,
}

/** V1.9.374 -- why a delivery did not end in SENT. */
enum class MeetingInvitationErrorClass { TRANSIENT_EXHAUSTED, PERMANENT, DELIVERY_UNCERTAIN, INVALID_ADDRESS, INTERRUPTED }

/** V1.9.374 -- the instance switch of the invitation mail plus whether the statute acknowledgement exists. */
@Serializable
data class MeetingInvitationMailSwitchDto(
    val enabled: Boolean,
    val statuteAcknowledged: Boolean,
    /** V1.9.378 -- mail invitations only to members with a recorded consent. */
    val consentRequired: Boolean = true,
    /** V1.9.378 -- a consent given online by the member counts. */
    val onlineConsentAccepted: Boolean = false,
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
    /** V1.9.378 -- members with an address but without a valid consent; they get no mail. */
    val skippedNoConsent: Int = 0,
    val consentRequired: Boolean = false,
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
    /** V1.9.378 -- counted from the delivery rows; NOT part of [failedCount]. */
    val skippedNoConsent: Int = 0,
    val consentRequired: Boolean = false,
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
    val skippedNoConsent: Int? = null,
)

/** V1.9.378 -- why a member of the audience has not been invited by e-mail. */
enum class MeetingInvitationGapReason {
    NO_CONSENT,
    CONSENT_REVOKED,
    CONSENT_OLD_ADDRESS,
    CONSENT_ONLINE_ONLY,
    NO_ADDRESS,
    DELIVERY_FAILED,
    DELIVERY_UNCERTAIN,
    DELIVERY_CANCELLED,
}

/** V1.9.378 -- one member who has to be invited another way. Never carries an e-mail address. */
@Serializable
data class MeetingInvitationGapEntryDto(
    val memberId: String,
    val displayName: String,
    val reason: MeetingInvitationGapReason,
    val hasPostalAddress: Boolean,
)

/** V1.9.378 -- the audience of a Sitzung minus those reached by e-mail. [mailEnabled] false: nothing to show. */
@Serializable
data class MeetingInvitationGapsDto(
    val mailEnabled: Boolean,
    val consentRequired: Boolean,
    val dispatched: Boolean,
    val audienceCount: Int,
    val sentCount: Int,
    val entries: List<MeetingInvitationGapEntryDto>,
)
