package network.lapis.cloud.server.governance.invitation

import network.lapis.cloud.server.config.SecretEnv

/**
 * V1.9.374 -- configuration of the invitation mail worker. Pure string parsing, **deliberately no fail-fast**: the feature is gated by the DB switch
 * `organization_settings.meeting_invitation_mail_enabled`, so [load] cannot know at startup whether it is used.
 */
class MeetingInvitationMailConfig(
    /** `LAPIS_MEETING_INVITATION_WORKER_ENABLED`, default `false`. Enable on exactly ONE instance of a deployment. */
    val workerEnabled: Boolean,
    /** `LAPIS_MEETING_INVITATION_POLL_INTERVAL_SECONDS`, default 30, at least 5. */
    val pollIntervalSeconds: Long,
    /** `LAPIS_MEETING_INVITATION_BATCH`, default 50, `coerceIn(1, 1000)`: deliveries claimed per pass. */
    val batchSize: Int,
    /** Attempts per delivery before it ends in FAILED / TRANSIENT_EXHAUSTED. */
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /** A claim older than this was abandoned mid-send: the outcome is unknown, so the delivery is NEVER resent automatically. */
    val claimTimeoutSeconds: Long = DEFAULT_CLAIM_TIMEOUT_SECONDS,
    /** Backoff before attempt n+1 is `retryBaseSeconds * 2^(n-1)`. */
    val retryBaseSeconds: Long = DEFAULT_RETRY_BASE_SECONDS,
) {
    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 4
        const val DEFAULT_CLAIM_TIMEOUT_SECONDS = 600L
        const val DEFAULT_RETRY_BASE_SECONDS = 60L
        private const val DEFAULT_POLL_INTERVAL_SECONDS = 30L
        private const val MIN_POLL_INTERVAL_SECONDS = 5L
        private const val DEFAULT_BATCH = 50

        fun load(env: (String) -> String? = SecretEnv::get): MeetingInvitationMailConfig =
            MeetingInvitationMailConfig(
                workerEnabled = env("LAPIS_MEETING_INVITATION_WORKER_ENABLED")?.trim().equals("true", ignoreCase = true),
                pollIntervalSeconds =
                    (env("LAPIS_MEETING_INVITATION_POLL_INTERVAL_SECONDS")?.trim()?.toLongOrNull() ?: DEFAULT_POLL_INTERVAL_SECONDS)
                        .coerceAtLeast(MIN_POLL_INTERVAL_SECONDS),
                batchSize = (env("LAPIS_MEETING_INVITATION_BATCH")?.trim()?.toIntOrNull() ?: DEFAULT_BATCH).coerceIn(1, 1000),
            )
    }
}
