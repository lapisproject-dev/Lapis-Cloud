package network.lapis.cloud.server.federation

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.contentType

private val logger = KotlinLogging.logger {}

/** V1.9.403 -- the two network operations of the federation RPCs, behind a seam so that tests never open a socket or resolve a name. */
internal interface FederationTransport {
    /** `null` on any failure, never throws (see [fetchActorDocument]). */
    suspend fun fetchActor(uri: String): ActorDocument?

    /**
     * Best-effort signed delivery: every failure (address policy, unreachable host, error status) is logged and swallowed. The private key never
     * leaves the server and is never logged.
     */
    suspend fun deliver(
        inboxUri: String,
        activityJson: String,
        actorUri: String,
        privateKeyPem: String,
    )
}

internal object DefaultFederationTransport : FederationTransport {
    override suspend fun fetchActor(uri: String): ActorDocument? = fetchActorDocument(uri)

    override suspend fun deliver(
        inboxUri: String,
        activityJson: String,
        actorUri: String,
        privateKeyPem: String,
    ) {
        runCatching {
            val target = requireSafeFederationUrl(urlString = inboxUri)
            val bodyBytes = activityJson.toByteArray(Charsets.UTF_8)
            val url = Url(inboxUri)
            val signed =
                HttpSignatures.sign(
                    method = "POST",
                    path = url.encodedPath,
                    host = url.host,
                    body = bodyBytes,
                    keyId = "$actorUri#main-key",
                    privateKeyPem = privateKeyPem,
                )
            federationHttpClient(target).use { client ->
                client.post(inboxUri) {
                    header(HttpHeaders.Date, signed.dateHeader)
                    header("Digest", signed.digestHeader)
                    header("Signature", signed.signatureHeader)
                    contentType(ContentType.parse(ACTIVITY_JSON_CONTENT_TYPE))
                    setBody(bodyBytes)
                }
            }
        }.onFailure { e ->
            logger.warn { "Federation delivery to $inboxUri failed (best-effort, relationship state unaffected): ${e::class.simpleName}" }
        }
    }
}
