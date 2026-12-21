package network.lapis.cloud.server.push

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.content.ByteArrayContent
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import network.lapis.cloud.server.federation.FederationIpPinningPlugin
import network.lapis.cloud.server.federation.SafeFederationTarget
import network.lapis.cloud.server.webhook.WebhookUrlCheck
import network.lapis.cloud.server.webhook.checkWebhookUrl

/** Status and the first [MAX_PUSH_RESPONSE_BYTES] bytes of an answer of a push service. */
internal class PushHttpResponse(
    val status: Int,
    val body: String = "",
)

/** The one outbound call of the push senders -- the test seam (no real push service is ever contacted by a test). */
internal fun interface PushHttp {
    suspend fun post(
        target: SafeFederationTarget,
        url: String,
        headers: Map<String, String>,
        contentType: String?,
        body: ByteArray,
    ): PushHttpResponse
}

/** Resolves and checks the address of an outbound push URL; `null` = refused. Blocking (DNS): never call it inside `transaction {}`. */
internal typealias PushNetworkCheck = (String) -> SafeFederationTarget?

internal val LIVE_PUSH_NETWORK_CHECK: PushNetworkCheck = { url ->
    (checkWebhookUrl(raw = url, allowInsecureHttp = false) as? WebhookUrlCheck.Ok)?.target
}

internal const val MAX_PUSH_RESPONSE_BYTES = 64L * 1024

/**
 * One client per request and per target (the pinning plugin asserts it), no redirects, bounded timeouts and deliberately NO logging
 * plugin: a push endpoint is a credential.
 */
internal fun pushHttpClient(target: SafeFederationTarget): HttpClient =
    HttpClient(CIO) {
        engine {
            https {
                serverName = target.originalHost
            }
        }
        install(FederationIpPinningPlugin) { this.target = target }
        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 5_000
            socketTimeoutMillis = 10_000
        }
        expectSuccess = false
        followRedirects = false
    }

internal class KtorPushHttp(
    private val clientFactory: (SafeFederationTarget) -> HttpClient = ::pushHttpClient,
) : PushHttp {
    override suspend fun post(
        target: SafeFederationTarget,
        url: String,
        headers: Map<String, String>,
        contentType: String?,
        body: ByteArray,
    ): PushHttpResponse =
        clientFactory(target).use { client ->
            client
                .preparePost(url) {
                    headers.forEach { (name, value) -> header(name, value) }
                    // Content-Length is set by the engine from this content (0 for the empty Web Push body).
                    setBody(ByteArrayContent(bytes = body, contentType = contentType?.let { ContentType.parse(it) }))
                }.execute { response ->
                    val bytes = response.bodyAsChannel().readRemaining(MAX_PUSH_RESPONSE_BYTES).readByteArray()
                    PushHttpResponse(status = response.status.value, body = bytes.decodeToString())
                }
        }
}
