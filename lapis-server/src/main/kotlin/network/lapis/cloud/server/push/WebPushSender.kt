package network.lapis.cloud.server.push

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

/**
 * What became of one send. [PERMANENT]: a documented device-specific rejection, counts towards disabling the device. [TRANSIENT]: anything
 * else (provider outage, operator key or configuration error, unknown answers), never counts. [GONE]: the subscription no longer exists.
 * [SKIPPED]: this server cannot serve the device's channel, the notification is dropped without penalty.
 */
internal enum class PushOutcome { SUCCESS, GONE, TRANSIENT, PERMANENT, SKIPPED }

/**
 * V1.9.379 -- Web Push (RFC 8030) with VAPID (RFC 8292) and an **empty body**: the push service learns that the device is notified,
 * never why or by whom. The service worker shows a fixed text.
 */
internal class WebPushSender(
    private val vapid: VapidKeys,
    private val subject: String,
    private val http: PushHttp,
    private val networkCheck: PushNetworkCheck = LIVE_PUSH_NETWORK_CHECK,
    private val clock: () -> Instant = Instant::now,
) {
    private class CachedJwt(
        val value: String,
        val expiresAt: Instant,
    )

    private val jwtCache = ConcurrentHashMap<String, CachedJwt>()

    suspend fun send(
        endpoint: String,
        ttlSeconds: Int = DEFAULT_PUSH_TTL_SECONDS,
    ): PushOutcome {
        // Checked again before EVERY send: a stored row is not trusted, and DNS may answer differently today (rebinding).
        val check = PushEndpointPolicy.checkSyntax(endpoint) as? PushEndpointCheck.Ok ?: return PushOutcome.PERMANENT
        // A refused address and a failed DNS lookup are indistinguishable here; a DNS outage must not kill devices, so retry (as FcmSender).
        val target = withContext(Dispatchers.IO) { networkCheck(check.url) } ?: return PushOutcome.TRANSIENT
        val audience = "https://" + URI(check.url).host.lowercase()
        val response =
            http.post(
                target = target,
                url = check.url,
                headers =
                    mapOf(
                        "Authorization" to "vapid t=${vapidJwt(audience)}, k=${vapid.publicKeyB64Url}",
                        "TTL" to ttlSeconds.toString(),
                        "Urgency" to "normal",
                    ),
                contentType = null,
                body = ByteArray(0),
            )
        return when (response.status) {
            201, 202 -> PushOutcome.SUCCESS
            404, 410 -> PushOutcome.GONE
            // Our request is constant (empty body, fixed headers), so a 400 concerns the subscription.
            400 -> PushOutcome.PERMANENT
            // Bad VAPID token or a key rotation (operator), or a subscription of another key: ambiguous, so never the device's fault.
            401, 403 -> {
                jwtCache.remove(audience)
                PushOutcome.TRANSIENT
            }
            else -> PushOutcome.TRANSIENT
        }
    }

    /** ES256 (JOSE signature, R||S) over `aud`, `exp` (12 h) and `sub`; cached per audience until one hour before expiry. */
    internal fun vapidJwt(audience: String): String {
        val now = clock()
        jwtCache[audience]?.let { if (Duration.between(now, it.expiresAt) > REFRESH_MARGIN) return it.value }
        val expiresAt = now.plus(LIFETIME)
        val jwt =
            SignedJWT(
                JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType.JWT).build(),
                JWTClaimsSet
                    .Builder()
                    .audience(audience)
                    .expirationTime(Date.from(expiresAt))
                    .subject(subject)
                    .build(),
            )
        jwt.sign(ECDSASigner(vapid.privateKey))
        val value = jwt.serialize()
        jwtCache[audience] = CachedJwt(value = value, expiresAt = expiresAt)
        return value
    }

    private companion object {
        val LIFETIME: Duration = Duration.ofHours(12)
        val REFRESH_MARGIN: Duration = Duration.ofHours(1)
    }
}
