package network.lapis.cloud.shared.domain

import kotlinx.serialization.Serializable

/**
 * V1.9.388 -- what a password confirmation ("step-up") is for. A confirmation is bound to exactly one purpose, to one session and to one
 * member, valid for 120 seconds and usable ONCE. Every purpose is ADMIN-only: the backup functions (V1.9.388), the consequential federation /
 * trust anchor actions (V1.9.403) and reopening a closed fiscal year (V1.9.404), of which some are also bound to the object they concern
 * (see [requiresSubject]).
 */
@Serializable
enum class StepUpPurpose {
    /** Export of the full backup with the private texts sealed in it. */
    BACKUP_EXPORT,

    /** Export of the full backup WITHOUT the private texts (only when the operator set no content key). */
    BACKUP_EXPORT_WITHOUT_PRIVATE,

    /** Restore of a backup (overwrites the instance). */
    BACKUP_RESTORE,

    /** V1.9.403: replace the active signing key of the Trust Anchor. */
    FEDERATION_KEY_ROTATE,

    /** V1.9.403: revoke one signing key (subject: its key id). */
    FEDERATION_KEY_REVOKE,

    /** V1.9.403: remove a server from the Trust Anchor pool (subject: its stored URI). */
    FEDERATION_POOL_REMOVE,

    /** V1.9.403: remove a trusted external anchor (subject: its stored URI). */
    FEDERATION_ANCHOR_REMOVE,

    /** V1.9.403: end or withdraw a server relationship (subject: its id). */
    FEDERATION_RELATIONSHIP_END,

    /** V1.9.404: reopen the latest closed fiscal year (subject: the year, four digits). */
    FISCAL_YEAR_REOPEN,
}

/** V1.9.403: whether a confirmation for this purpose is bound to one object (the `subject` of [StepUpRequest]). */
fun StepUpPurpose.requiresSubject(): Boolean =
    when (this) {
        StepUpPurpose.FEDERATION_KEY_REVOKE,
        StepUpPurpose.FEDERATION_POOL_REMOVE,
        StepUpPurpose.FEDERATION_ANCHOR_REMOVE,
        StepUpPurpose.FEDERATION_RELATIONSHIP_END,
        StepUpPurpose.FISCAL_YEAR_REOPEN,
        -> true
        StepUpPurpose.BACKUP_EXPORT,
        StepUpPurpose.BACKUP_EXPORT_WITHOUT_PRIVATE,
        StepUpPurpose.BACKUP_RESTORE,
        StepUpPurpose.FEDERATION_KEY_ROTATE,
        -> false
    }

/** `POST /api/auth/step-up` body. The password is never logged and never echoed. */
@Serializable
data class StepUpRequest(
    val password: String,
    val purpose: StepUpPurpose,
    /** V1.9.403: required exactly for the purposes of [requiresSubject]. */
    val subject: String? = null,
)
