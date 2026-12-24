package network.lapis.cloud.shared.domain

import kotlinx.serialization.Serializable

/**
 * V1.9.388 -- what a password confirmation ("step-up") is for. A confirmation is bound to exactly one purpose, to one session and to one
 * member, valid for 120 seconds and usable ONCE. All three purposes are backup functions and therefore ADMIN-only.
 */
@Serializable
enum class StepUpPurpose {
    /** Export of the full backup with the private texts sealed in it. */
    BACKUP_EXPORT,

    /** Export of the full backup WITHOUT the private texts (only when the operator set no content key). */
    BACKUP_EXPORT_WITHOUT_PRIVATE,

    /** Restore of a backup (overwrites the instance). */
    BACKUP_RESTORE,
}

/** `POST /api/auth/step-up` body. The password is never logged and never echoed. */
@Serializable
data class StepUpRequest(
    val password: String,
    val purpose: StepUpPurpose,
)
