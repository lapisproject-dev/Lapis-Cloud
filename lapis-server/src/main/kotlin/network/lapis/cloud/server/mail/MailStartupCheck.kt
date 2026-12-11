package network.lapis.cloud.server.mail

import io.github.oshai.kotlinlogging.KotlinLogging
import network.lapis.cloud.server.federation.FederationConfig

private val logger = KotlinLogging.logger {}

/**
 * V1.9.361 -- startup verification of [MailProviderState]: fail-fast on [MailProviderState.Incomplete] (variable NAMES only, never
 * values), an informational line for an active provider. SMTP and "nothing configured" keep their historical texts
 * ([SmtpStartupCheck]); a configuration without a provider is as before an honest, disclosed non-delivery.
 */
object MailStartupCheck {
    fun verifyAndLog(state: MailProviderState) {
        when (state) {
            is MailProviderState.NotConfigured -> SmtpStartupCheck.verifyAndLog(SmtpConfigState.NotConfigured)
            is MailProviderState.Smtp -> SmtpStartupCheck.verifyAndLog(SmtpConfigState.Configured(state.config))
            is MailProviderState.SendGrid -> {
                val c = state.config
                logger.info {
                    "SendGrid transport active: region=${c.region} host=${c.region.host} from=${c.sender.fromAddress} " +
                        "fromName=${c.sender.fromDisplayName} (API key redacted)."
                }
                if (!FederationConfig.publicBaseUrl.startsWith("https://")) {
                    logger.warn {
                        "SendGrid is active, but LAPIS_PUBLIC_BASE_URL ('${FederationConfig.publicBaseUrl}') " +
                            "is not https:// -- sent mails will contain unusable links."
                    }
                }
            }
            is MailProviderState.Incomplete -> {
                val missingPart = if (state.missing.isEmpty()) "" else "missing: ${state.missing.joinToString(", ")}"
                val invalidPart = if (state.invalid.isEmpty()) "" else "invalid: ${state.invalid.joinToString(", ")}"
                val detail = listOf(missingPart, invalidPart).filter { it.isNotBlank() }.joinToString("; ")
                error(
                    "Mail configuration is incomplete or invalid ($detail) -- a mail provider was opted in " +
                        "(LAPIS_SMTP_* or ${MailProviderConfig.ENV_PROVIDER}), but the configuration is not complete/valid. " +
                        "SMTP needs LAPIS_SMTP_HOST/USERNAME/PASSWORD/FROM_ADDRESS/FROM_NAME; SendGrid " +
                        "(${MailProviderConfig.ENV_PROVIDER}=sendgrid) needs ${SendGridConfig.ENV_API_KEY}/" +
                        "LAPIS_SMTP_FROM_ADDRESS/LAPIS_SMTP_FROM_NAME. See docs/architecture/mail-provider-sendgrid.adoc.",
                )
            }
        }
    }
}
