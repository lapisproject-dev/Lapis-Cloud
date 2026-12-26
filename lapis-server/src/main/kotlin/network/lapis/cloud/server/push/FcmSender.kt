package network.lapis.cloud.server.push

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.util.Date

/**
 * V1.9.379 -- FCM HTTP v1 with a **data-only** message that says nothing but "new_message". Both URLs are constants; nothing from the
 * service account file decides where a request goes.
 */
internal class FcmSender(
    private val account: FcmServiceAccount,
    private val http: PushHttp,
    private val networkCheck: PushNetworkCheck = LIVE_PUSH_NETWORK_CHECK,
    private val clock: () -> Instant = Instant::now,
) {
    private class AccessToken(
        val value: String,
        val expiresAt: Instant,
    )

    private val mutex = Mutex()
    private var cached: AccessToken? = null

    suspend fun send(
        token: String,
        ttlSeconds: Int = DEFAULT_PUSH_TTL_SECONDS,
    ): PushOutcome {
        // A failing OAuth exchange is the operator's problem, not the device's: transient, never "permanent".
        val accessToken = accessToken() ?: return PushOutcome.TRANSIENT
        val url = "https://fcm.googleapis.com/v1/projects/${account.projectId}/messages:send"
        val target = withContext(Dispatchers.IO) { networkCheck(url) } ?: return PushOutcome.TRANSIENT
        val response =
            http.post(
                target = target,
                url = url,
                headers = mapOf("Authorization" to "Bearer $accessToken"),
                contentType = "application/json",
                body = messageJson(token = token, ttlSeconds = ttlSeconds).toByteArray(Charsets.UTF_8),
            )
        if (response.status in 200..299) return PushOutcome.SUCCESS
        val code = fcmErrorCode(response.body)
        return when {
            code == "UNREGISTERED" -> PushOutcome.GONE
            // The token belongs to another sender.
            code == "SENDER_ID_MISMATCH" -> PushOutcome.PERMANENT
            // INVALID_ARGUMENT: the payload is constant, so it is the token.
            response.status == 400 -> PushOutcome.PERMANENT
            response.status == 401 -> {
                mutex.withLock { cached = null }
                PushOutcome.TRANSIENT
            }
            // Including 404 without UNREGISTERED (wrong project id) and 403 PERMISSION_DENIED: operator errors, never the device's.
            else -> PushOutcome.TRANSIENT
        }
    }

    internal fun messageJson(
        token: String,
        ttlSeconds: Int = DEFAULT_PUSH_TTL_SECONDS,
    ): String =
        buildJsonObject {
            putJsonObject("message") {
                put("token", token)
                putJsonObject("data") { put("t", "new_message") }
                putJsonObject("android") {
                    put("priority", "HIGH")
                    put("ttl", "${ttlSeconds}s")
                    put("collapse_key", "lapis-msg")
                }
            }
        }.toString()

    /** The first `error.details[*].errorCode` of an FCM v1 error answer, or null. The body is never logged. */
    internal fun fcmErrorCode(body: String): String? =
        runCatching {
            val error = (Json.parseToJsonElement(body) as JsonObject)["error"] as JsonObject
            (error["details"] as JsonArray).firstNotNullOfOrNull { detail ->
                ((detail as? JsonObject)?.get("errorCode") as? JsonPrimitive)?.takeIf { it.isString }?.content
            }
        }.getOrNull()

    private suspend fun accessToken(): String? =
        mutex.withLock {
            val now = clock()
            cached?.let { if (Duration.between(now, it.expiresAt) > REFRESH_MARGIN) return@withLock it.value }
            val assertion =
                SignedJWT(
                    JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).build(),
                    JWTClaimsSet
                        .Builder()
                        .issuer(account.clientEmail)
                        .claim("scope", SCOPE)
                        .audience(TOKEN_URL)
                        .issueTime(Date.from(now))
                        .expirationTime(Date.from(now.plusSeconds(3600)))
                        .build(),
                ).apply { sign(RSASSASigner(account.privateKey)) }.serialize()
            val target = withContext(Dispatchers.IO) { networkCheck(TOKEN_URL) } ?: return@withLock null
            val form =
                "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", Charsets.UTF_8) +
                    "&assertion=" + URLEncoder.encode(assertion, Charsets.UTF_8)
            val response =
                http.post(
                    target = target,
                    url = TOKEN_URL,
                    headers = emptyMap(),
                    contentType = "application/x-www-form-urlencoded",
                    body = form.toByteArray(Charsets.UTF_8),
                )
            if (response.status !in 200..299) return@withLock null
            val parsed =
                runCatching {
                    val obj = Json.parseToJsonElement(response.body) as JsonObject
                    val value = (obj.getValue("access_token") as JsonPrimitive).content
                    val seconds = (obj.getValue("expires_in") as JsonPrimitive).content.toLong()
                    AccessToken(value = value, expiresAt = now.plusSeconds(seconds.coerceIn(0, 3600)))
                }.getOrNull() ?: return@withLock null
            cached = parsed
            parsed.value
        }

    internal companion object {
        const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        const val SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
        private val REFRESH_MARGIN: Duration = Duration.ofMinutes(5)
    }
}
