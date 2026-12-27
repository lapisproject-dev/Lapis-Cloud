package network.lapis.cloud.server.security

import io.ktor.server.application.ApplicationCall
import network.lapis.cloud.server.federation.FederationUri
import network.lapis.cloud.shared.domain.StepUpPurpose
import kotlin.uuid.Uuid

/** V1.9.403 -- consumes the password confirmation an RPC needs. A seam: test-header authentication has no session and therefore no grant. */
internal fun interface StepUpGate {
    fun consume(
        call: ApplicationCall,
        memberId: Uuid,
        purpose: StepUpPurpose,
        subject: String?,
    ): Boolean
}

/** The real gate: a real session only (no test header, no API key), one grant, one use, bound to the subject. */
internal class SessionStepUpGate(
    private val grants: StepUpGrants = StepUpGrants.shared,
) : StepUpGate {
    override fun consume(
        call: ApplicationCall,
        memberId: Uuid,
        purpose: StepUpPurpose,
        subject: String?,
    ): Boolean {
        val rawToken = extractSessionToken(call) ?: return false
        return grants.consume(
            sessionTokenHash = SessionTokens.hash(rawToken),
            memberId = memberId,
            purpose = purpose,
            subject = subject?.let { canonicalStepUpSubject(purpose = purpose, subject = it) },
        )
    }
}

private const val MAX_STEP_UP_SUBJECT_LENGTH = 2048
private val KEY_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,128}")
private val YEAR_PATTERN = Regex("[0-9]{4}")

/**
 * V1.9.403 -- the canonical spelling of the subject a confirmation is bound to; `null` for a subject that cannot be one. Used by the route (which
 * stores the grant) AND the gate (which compares), so both sides agree. A URI that older versions stored unnormalised keeps its own spelling.
 */
internal fun canonicalStepUpSubject(
    purpose: StepUpPurpose,
    subject: String,
): String? {
    if (subject.isEmpty() || subject.length > MAX_STEP_UP_SUBJECT_LENGTH) return null
    return when (purpose) {
        StepUpPurpose.FEDERATION_RELATIONSHIP_END -> runCatching { Uuid.parse(subject).toString() }.getOrNull()
        StepUpPurpose.FEDERATION_KEY_REVOKE -> subject.takeIf { KEY_ID_PATTERN.matches(it) }
        StepUpPurpose.FEDERATION_POOL_REMOVE, StepUpPurpose.FEDERATION_ANCHOR_REMOVE ->
            FederationUri.normalizeOrNull(subject)?.value ?: subject
        StepUpPurpose.FISCAL_YEAR_REOPEN -> subject.takeIf { YEAR_PATTERN.matches(it) && it.toInt() in 1900..9999 }
        StepUpPurpose.BACKUP_EXPORT,
        StepUpPurpose.BACKUP_EXPORT_WITHOUT_PRIVATE,
        StepUpPurpose.BACKUP_RESTORE,
        StepUpPurpose.FEDERATION_KEY_ROTATE,
        -> null
    }
}
