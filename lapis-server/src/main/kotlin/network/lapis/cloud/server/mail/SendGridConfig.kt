package network.lapis.cloud.server.mail

/** The two SendGrid API regions. The host literals live ONLY here -- there is deliberately no variable for a base URL or host (SSRF). */
enum class SendGridRegion(
    val host: String,
) {
    GLOBAL("api.sendgrid.com"),
    EU("api.eu.sendgrid.com"),
}

/**
 * V1.9.361 -- SendGrid transport settings, from `LAPIS_SENDGRID_API_KEY` (a secret: also readable via `_FILE`, see `SecretEnv`) and
 * `LAPIS_SENDGRID_REGION` (`global` default | `eu`). The sender identity is the shared [MailSenderIdentity]. Instances only come from
 * [MailProviderConfig.load]. The API key is never logged and never part of [toString].
 */
class SendGridConfig private constructor(
    val apiKey: String,
    val region: SendGridRegion,
    val sender: MailSenderIdentity,
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    val socketTimeoutMs: Long = DEFAULT_SOCKET_TIMEOUT_MS,
    val baseRequestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
) {
    override fun toString(): String =
        "SendGridConfig(apiKey=<redacted>, region=$region, from=${sender.fromAddress}, fromName=${sender.fromDisplayName}, " +
            "replyTo=${sender.replyTo})"

    companion object {
        const val ENV_API_KEY = "LAPIS_SENDGRID_API_KEY"
        const val ENV_REGION = "LAPIS_SENDGRID_REGION"
        const val MAX_API_KEY_LENGTH = 512
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000L
        const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000L

        /** Every variable that exists for SendGrid only (used to detect leftovers in smtp mode). */
        internal val ALL_ENV_KEYS = listOf(ENV_API_KEY, ENV_REGION)

        /** True when [key] is usable as a bearer token: no control characters, no whitespace, not too long. */
        internal fun isValidApiKey(key: String): Boolean =
            key.isNotEmpty() && key.length <= MAX_API_KEY_LENGTH && key.none { it.isISOControl() || it.isWhitespace() }

        internal fun parseRegion(raw: String?): SendGridRegion? =
            when (raw?.trim()?.lowercase()) {
                null, "", "global" -> SendGridRegion.GLOBAL
                "eu" -> SendGridRegion.EU
                else -> null
            }

        /** Only [MailProviderConfig] calls this; test seams may pass shorter timeouts. */
        internal fun create(
            apiKey: String,
            region: SendGridRegion,
            sender: MailSenderIdentity,
            connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
            socketTimeoutMs: Long = DEFAULT_SOCKET_TIMEOUT_MS,
            baseRequestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
        ): SendGridConfig =
            SendGridConfig(
                apiKey = apiKey,
                region = region,
                sender = sender,
                connectTimeoutMs = connectTimeoutMs,
                socketTimeoutMs = socketTimeoutMs,
                baseRequestTimeoutMs = baseRequestTimeoutMs,
            )
    }
}
