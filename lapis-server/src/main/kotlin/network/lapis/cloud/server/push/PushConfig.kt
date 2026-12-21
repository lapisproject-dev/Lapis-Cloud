package network.lapis.cloud.server.push

import com.nimbusds.jose.util.Base64URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import network.lapis.cloud.server.config.SecretEnv
import network.lapis.cloud.server.crypto.SecretBox
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/** The VAPID key pair (P-256) of this server. [publicKeyRaw] is the uncompressed point (65 bytes). */
internal class VapidKeys(
    val privateKey: ECPrivateKey,
    val publicKeyRaw: ByteArray,
    val publicKeyB64Url: String,
) {
    override fun toString(): String = "VapidKeys(<redacted>)"
}

/** The parts of a Google service account that FCM needs. `token_uri` of the file is deliberately not read (SSRF). */
internal class FcmServiceAccount(
    val projectId: String,
    val clientEmail: String,
    val privateKey: RSAPrivateKey,
) {
    override fun toString(): String = "FcmServiceAccount(<redacted>)"
}

/**
 * V1.9.379 -- the operator configuration of push notifications. Nothing set: `null`, push is completely off. Anything set partially or
 * wrongly stops the start (fail fast); the message names only the variable, never a value.
 */
internal class PushConfig(
    val vapid: VapidKeys?,
    val subject: String?,
    val fcm: FcmServiceAccount?,
) {
    val webPushConfigured: Boolean get() = vapid != null && subject != null

    override fun toString(): String = "PushConfig(webPush=$webPushConfigured, fcm=${fcm != null})"

    companion object {
        const val ENV_PRIVATE_KEY = "LAPIS_WEBPUSH_VAPID_PRIVATE_KEY"
        const val ENV_PUBLIC_KEY = "LAPIS_WEBPUSH_VAPID_PUBLIC_KEY"
        const val ENV_SUBJECT = "LAPIS_WEBPUSH_SUBJECT"
        const val ENV_FCM = "LAPIS_FCM_SERVICE_ACCOUNT"
        private const val ENV_SECRET_KEY = "LAPIS_SECRET_ENCRYPTION_KEY"

        private val PROJECT_ID = Regex("^[a-z][a-z0-9-]{4,29}$")

        /** The cipher for the stored device tokens, or `null` if `LAPIS_SECRET_ENCRYPTION_KEY` is absent or unusable. */
        fun secretBox(env: (String) -> String? = SecretEnv::get): SecretBox? {
            val raw = env(ENV_SECRET_KEY)?.trim().orEmpty()
            if (raw.isEmpty()) return null
            val key = runCatching { Base64.getDecoder().decode(raw) }.getOrNull() ?: return null
            return if (key.size == SecretBox.KEY_SIZE_BYTES) SecretBox(key) else null
        }

        fun load(
            env: (String) -> String? = SecretEnv::get,
            secretBoxAvailable: Boolean,
        ): PushConfig? {
            val privateRaw = env(ENV_PRIVATE_KEY)?.trim().orEmpty()
            val publicRaw = env(ENV_PUBLIC_KEY)?.trim().orEmpty()
            val subject = env(ENV_SUBJECT)?.trim().orEmpty()
            val fcmRaw = env(ENV_FCM)?.trim().orEmpty()
            val anyWebPush = privateRaw.isNotEmpty() || publicRaw.isNotEmpty() || subject.isNotEmpty()
            if (!anyWebPush && fcmRaw.isEmpty()) return null
            check(secretBoxAvailable) { "Push is configured but $ENV_SECRET_KEY is missing or invalid." }
            val vapid =
                if (anyWebPush) {
                    check(privateRaw.isNotEmpty()) { "$ENV_PRIVATE_KEY is missing." }
                    check(publicRaw.isNotEmpty()) { "$ENV_PUBLIC_KEY is missing." }
                    check(subject.isNotEmpty()) { "$ENV_SUBJECT is missing." }
                    check(isValidSubject(subject)) { "$ENV_SUBJECT must be a mailto: or https: address." }
                    loadVapid(privateRaw = privateRaw, publicRaw = publicRaw)
                } else {
                    null
                }
            return PushConfig(
                vapid = vapid,
                subject = subject.ifEmpty { null },
                fcm = if (fcmRaw.isEmpty()) null else loadServiceAccount(fcmRaw),
            )
        }

        private fun isValidSubject(subject: String): Boolean =
            (subject.startsWith("mailto:") && subject.length > "mailto:".length) ||
                (subject.startsWith("https://") && subject.length > "https://".length)

        private fun loadVapid(
            privateRaw: String,
            publicRaw: String,
        ): VapidKeys {
            val params =
                AlgorithmParameters
                    .getInstance("EC")
                    .apply { init(ECGenParameterSpec("secp256r1")) }
                    .getParameterSpec(ECParameterSpec::class.java)
            val factory = KeyFactory.getInstance("EC")
            val privateKey =
                runCatching {
                    val bytes = Base64URL(privateRaw).decode()
                    require(bytes.size == 32)
                    val scalar = BigInteger(1, bytes)
                    require(scalar.signum() > 0 && scalar < params.order)
                    factory.generatePrivate(ECPrivateKeySpec(scalar, params)) as ECPrivateKey
                }.getOrElse { error("$ENV_PRIVATE_KEY is not a base64url P-256 private key (32 bytes).") }
            val publicBytes = runCatching { Base64URL(publicRaw).decode() }.getOrNull()
            check(publicBytes != null && publicBytes.size == 65 && publicBytes[0] == 0x04.toByte()) {
                "$ENV_PUBLIC_KEY is not an uncompressed base64url P-256 point (65 bytes)."
            }
            val matches =
                runCatching {
                    val point =
                        ECPoint(
                            BigInteger(1, publicBytes.copyOfRange(1, 33)),
                            BigInteger(1, publicBytes.copyOfRange(33, 65)),
                        )
                    val publicKey = factory.generatePublic(ECPublicKeySpec(point, params)) as ECPublicKey
                    val probe = "lapis-vapid-pair-check".toByteArray()
                    val signature =
                        Signature.getInstance("SHA256withECDSA").run {
                            initSign(privateKey)
                            update(probe)
                            sign()
                        }
                    Signature.getInstance("SHA256withECDSA").run {
                        initVerify(publicKey)
                        update(probe)
                        verify(signature)
                    }
                }.getOrDefault(false)
            check(matches) { "$ENV_PUBLIC_KEY does not belong to $ENV_PRIVATE_KEY." }
            return VapidKeys(
                privateKey = privateKey,
                publicKeyRaw = publicBytes,
                publicKeyB64Url = Base64URL.encode(publicBytes).toString(),
            )
        }

        private fun loadServiceAccount(json: String): FcmServiceAccount =
            runCatching {
                val obj = Json.parseToJsonElement(json) as JsonObject

                fun text(name: String): String {
                    val primitive = obj.getValue(name) as JsonPrimitive
                    require(primitive.isString && primitive.content.isNotBlank())
                    return primitive.content
                }
                val projectId = text("project_id")
                require(PROJECT_ID.matches(projectId))
                val pem =
                    text("private_key")
                        .replace("-----BEGIN PRIVATE KEY-----", "")
                        .replace("-----END PRIVATE KEY-----", "")
                        .filterNot { it.isWhitespace() }
                val key =
                    KeyFactory
                        .getInstance("RSA")
                        .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem))) as RSAPrivateKey
                FcmServiceAccount(projectId = projectId, clientEmail = text("client_email"), privateKey = key)
                // No cause and no parser message: both could quote the file.
            }.getOrElse { error("$ENV_FCM is not a usable service account file.") }
    }
}
