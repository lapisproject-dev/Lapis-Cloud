package network.lapis.cloud.server.mail

import io.ktor.client.HttpClient

/**
 * V1.9.361 -- the ONLY place in production code that constructs a concrete [MailTransport] (a tripwire test enforces this).
 * [SendGridMailTransport] owns an HTTP client and is [AutoCloseable]: close it when the server stops.
 */
internal fun createMailTransport(
    state: MailProviderState,
    sendGridHttpClient: (SendGridConfig) -> HttpClient = ::sendGridHttpClient,
): MailTransport =
    when (state) {
        is MailProviderState.Smtp -> JakartaMailTransport(config = state.config)
        is MailProviderState.SendGrid -> SendGridMailTransport(config = state.config, httpClient = sendGridHttpClient(state.config))
        is MailProviderState.NotConfigured, is MailProviderState.Incomplete -> NoOpMailTransport()
    }
