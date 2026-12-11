package network.lapis.cloud.server.mail

/**
 * V1.9.361 -- the provider-independent sender identity of every outgoing mail: `LAPIS_SMTP_FROM_ADDRESS`, `LAPIS_SMTP_FROM_NAME`
 * and the optional `LAPIS_SMTP_REPLY_TO`. These three variables keep their historical `SMTP` names and apply to BOTH mail
 * providers (SMTP and SendGrid) -- renaming them would break every existing deployment.
 */
data class MailSenderIdentity(
    val fromAddress: String,
    val fromDisplayName: String,
    val replyTo: String?,
) {
    companion object {
        const val ENV_FROM_ADDRESS = SmtpConfig.ENV_FROM_ADDRESS
        const val ENV_FROM_NAME = SmtpConfig.ENV_FROM_NAME
        const val ENV_REPLY_TO = SmtpConfig.ENV_REPLY_TO

        /** True when [name] cannot be used as a display name (header-injection guard, same rule as [SmtpConfig.load]). */
        internal fun isInvalidDisplayName(name: String): Boolean = name.contains('\r') || name.contains('\n')

        /**
         * Pure string validation, same rules as [SmtpConfig.load] applies to these three variables. Appends variable NAMES (never
         * values) to [missing]/[invalid]; returns the identity only when nothing was appended by this call.
         */
        internal fun load(
            env: (String) -> String?,
            missing: MutableList<String>,
            invalid: MutableList<String>,
        ): MailSenderIdentity? {
            fun value(key: String): String? = env(key)?.trim()?.takeUnless { it.isBlank() }
            val missingBefore = missing.size
            val invalidBefore = invalid.size
            val fromAddress = value(ENV_FROM_ADDRESS)
            val fromName = value(ENV_FROM_NAME)
            val replyTo = value(ENV_REPLY_TO)
            if (fromAddress == null) missing += ENV_FROM_ADDRESS
            if (fromName == null) missing += ENV_FROM_NAME
            if (fromAddress != null && !isValidMailboxAddress(fromAddress)) invalid += ENV_FROM_ADDRESS
            if (fromName != null && isInvalidDisplayName(fromName)) invalid += ENV_FROM_NAME
            if (replyTo != null && !isValidMailboxAddress(replyTo)) invalid += ENV_REPLY_TO
            if (missing.size != missingBefore || invalid.size != invalidBefore) return null
            return MailSenderIdentity(
                fromAddress = requireNotNull(fromAddress),
                fromDisplayName = requireNotNull(fromName),
                replyTo = replyTo,
            )
        }
    }
}
