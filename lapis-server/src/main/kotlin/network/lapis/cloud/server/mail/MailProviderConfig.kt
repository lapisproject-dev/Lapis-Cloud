package network.lapis.cloud.server.mail

import network.lapis.cloud.server.config.SecretEnv

/**
 * V1.9.361 -- result of [MailProviderConfig.load]: which mail provider is active. [isConfigured] is THE gate every "is mail on?"
 * decision in the server uses (it replaces the former `is SmtpConfigState.Configured` checks -- with SendGrid active such a check
 * would silently swallow every mail). Named `MailProviderState` because `MailDeliveryState` already exists in `lapis-shared` (a DTO).
 */
sealed interface MailProviderState {
    val isConfigured: Boolean
    val sender: MailSenderIdentity?

    data object NotConfigured : MailProviderState {
        override val isConfigured: Boolean get() = false
        override val sender: MailSenderIdentity? get() = null
    }

    data class Smtp(
        val config: SmtpConfig,
    ) : MailProviderState {
        override val isConfigured: Boolean get() = true
        override val sender: MailSenderIdentity get() = config.sender
    }

    data class SendGrid(
        val config: SendGridConfig,
    ) : MailProviderState {
        override val isConfigured: Boolean get() = true
        override val sender: MailSenderIdentity get() = config.sender
    }

    /** Opted in but broken -- [MailStartupCheck] turns this into a startup failure. Names only, never values. */
    data class Incomplete(
        val missing: List<String>,
        val invalid: List<String>,
    ) : MailProviderState {
        override val isConfigured: Boolean get() = false
        override val sender: MailSenderIdentity? get() = null
    }
}

/**
 * V1.9.361 -- `LAPIS_MAIL_PROVIDER` (`smtp` default | `sendgrid`). Pure string validation, no I/O, never throws.
 *
 * - `smtp` (or unset): exactly [SmtpConfig.load]; any `LAPIS_SENDGRID_*` variable set on top is an operator error (Incomplete).
 * - `sendgrid`: requires `LAPIS_SENDGRID_API_KEY` + `LAPIS_SMTP_FROM_ADDRESS` + `LAPIS_SMTP_FROM_NAME` (`LAPIS_SMTP_REPLY_TO`
 *   optional); any of `LAPIS_SMTP_HOST/PORT/USERNAME/PASSWORD` set on top is an operator error. [SmtpConfig.load] is never called
 *   here -- it would report the missing host as Incomplete.
 */
object MailProviderConfig {
    const val ENV_PROVIDER = "LAPIS_MAIL_PROVIDER"

    private val SMTP_ONLY_KEYS =
        listOf(SmtpConfig.ENV_HOST, SmtpConfig.ENV_PORT, SmtpConfig.ENV_USERNAME, SmtpConfig.ENV_PASSWORD)

    fun load(env: (String) -> String? = SecretEnv::get): MailProviderState {
        fun value(key: String): String? = env(key)?.trim()?.takeUnless { it.isBlank() }

        return when (value(ENV_PROVIDER)?.lowercase()) {
            null, "smtp" -> {
                val leftovers = SendGridConfig.ALL_ENV_KEYS.filter { value(it) != null }
                if (leftovers.isNotEmpty()) {
                    return MailProviderState.Incomplete(
                        missing = emptyList(),
                        invalid = leftovers.map { "$it (set although $ENV_PROVIDER is not sendgrid)" },
                    )
                }
                when (val smtp = SmtpConfig.load(env)) {
                    is SmtpConfigState.NotConfigured -> MailProviderState.NotConfigured
                    is SmtpConfigState.Configured -> MailProviderState.Smtp(smtp.config)
                    is SmtpConfigState.Incomplete -> MailProviderState.Incomplete(missing = smtp.missing, invalid = smtp.invalid)
                }
            }

            "sendgrid" -> loadSendGrid(env)

            else -> MailProviderState.Incomplete(missing = emptyList(), invalid = listOf("$ENV_PROVIDER (must be smtp or sendgrid)"))
        }
    }

    private fun loadSendGrid(env: (String) -> String?): MailProviderState {
        fun value(key: String): String? = env(key)?.trim()?.takeUnless { it.isBlank() }

        val missing = mutableListOf<String>()
        val invalid = mutableListOf<String>()
        val apiKey = value(SendGridConfig.ENV_API_KEY)
        if (apiKey == null) {
            missing += SendGridConfig.ENV_API_KEY
        } else if (!SendGridConfig.isValidApiKey(apiKey)) {
            invalid += SendGridConfig.ENV_API_KEY
        }
        val region = SendGridConfig.parseRegion(value(SendGridConfig.ENV_REGION))
        if (region == null) invalid += "${SendGridConfig.ENV_REGION} (must be global or eu)"
        val sender = MailSenderIdentity.load(env = env, missing = missing, invalid = invalid)
        invalid += SMTP_ONLY_KEYS.filter { value(it) != null }.map { "$it (set although $ENV_PROVIDER=sendgrid)" }

        if (missing.isNotEmpty() || invalid.isNotEmpty()) return MailProviderState.Incomplete(missing = missing, invalid = invalid)
        return MailProviderState.SendGrid(
            SendGridConfig.create(apiKey = requireNotNull(apiKey), region = requireNotNull(region), sender = requireNotNull(sender)),
        )
    }
}
