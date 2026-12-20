package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/** V1.9.378 -- how a consent in e-mail invitations (or its revocation) is evidenced. */
enum class InvitationConsentEvidence { SELF_ONLINE, WRITTEN_ON_FILE }

/** V1.9.378 -- why there is no VALID consent; `null` elsewhere means valid or not required. */
enum class InvitationConsentGap { NONE, REVOKED, ADDRESS_CHANGED, ONLINE_NOT_ACCEPTED }

enum class InvitationConsentAuditKind { GRANTED, REVOKED, REPLACED }

/** V1.9.378 -- one row of the consent ledger. */
@Serializable
data class InvitationConsentEntryDto(
    val id: String,
    val address: String,
    val evidence: InvitationConsentEvidence,
    val grantedOn: LocalDate,
    val reference: String?,
    val recordedAt: LocalDateTime,
    val recordedByName: String?,
    val revokedAt: LocalDateTime?,
    val revokedByName: String?,
    val revocationEvidence: InvitationConsentEvidence?,
)

/** V1.9.378 -- the member's own view. */
@Serializable
data class OwnInvitationConsentDto(
    val consentRequired: Boolean,
    val onlineAccepted: Boolean,
    val currentAddress: String?,
    val addressVerified: Boolean,
    val active: InvitationConsentEntryDto?,
    /** `null` = valid, or no consent required. */
    val gap: InvitationConsentGap?,
)

/** V1.9.378 -- the board/admin view of one member; [history] newest first. */
@Serializable
data class MemberInvitationConsentAdminDto(
    val memberId: String,
    val currentAddress: String?,
    val gap: InvitationConsentGap?,
    val history: List<InvitationConsentEntryDto>,
    /** A BOARD caller looking at an ADMIN gets a marked, value-free answer (peer protection). */
    val protectedTarget: Boolean = false,
)

@Serializable
data class RecordWrittenInvitationConsentInput(
    val memberId: String,
    val address: String,
    val grantedOn: LocalDate,
    val reference: String?,
)

/** V1.9.378 -- audit snapshot of an [AuditEntityType.MEMBER_INVITATION_CONSENT] entry. NEVER an address, a name or a reference. */
@Serializable
data class InvitationConsentAuditSnapshot(
    val kind: InvitationConsentAuditKind,
    val memberId: String,
    val consentId: String,
    val previousConsentId: String? = null,
    val evidence: InvitationConsentEvidence,
    val byAdmin: Boolean,
    val grantedOn: LocalDate? = null,
)
