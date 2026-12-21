package network.lapis.cloud.server.push

import java.net.URI
import java.util.Base64

/** What a device is, as far as its member needs to tell it apart. Stored as the name (`push_device.label`). */
internal enum class PushDeviceLabel { CHROMIUM, FIREFOX, SAFARI, EDGE, APP }

internal sealed interface PushEndpointCheck {
    data class Ok(
        val url: String,
        val label: PushDeviceLabel,
    ) : PushEndpointCheck

    data object Rejected : PushEndpointCheck
}

/**
 * V1.9.379 -- the SSRF allowlist of Web Push endpoints. Purely syntactic (no DNS); the network check with address pinning follows
 * separately, at registration and again before every send. Parsed with [java.net.URI], not with Ktor's lenient parser.
 */
internal object PushEndpointPolicy {
    const val MAX_ENDPOINT_LENGTH = 2048

    private val EXACT_HOSTS =
        mapOf(
            "fcm.googleapis.com" to PushDeviceLabel.CHROMIUM,
            "updates.push.services.mozilla.com" to PushDeviceLabel.FIREFOX,
            "web.push.apple.com" to PushDeviceLabel.SAFARI,
        )
    private const val WINDOWS_SUFFIX = ".notify.windows.com"
    private val HOST_LABELS = Regex("^[a-z0-9-]+(\\.[a-z0-9-]+)*$")

    fun checkSyntax(raw: String): PushEndpointCheck {
        if (raw.isEmpty() || raw.length > MAX_ENDPOINT_LENGTH) return PushEndpointCheck.Rejected
        if (raw.any { it.code !in 0x21..0x7E }) return PushEndpointCheck.Rejected
        val uri = runCatching { URI(raw) }.getOrNull() ?: return PushEndpointCheck.Rejected
        if (uri.scheme != "https") return PushEndpointCheck.Rejected
        if (uri.rawUserInfo != null || uri.rawFragment != null) return PushEndpointCheck.Rejected
        if (uri.port != -1 && uri.port != 443) return PushEndpointCheck.Rejected
        val host = uri.host?.lowercase() ?: return PushEndpointCheck.Rejected
        val label = labelForHost(host) ?: return PushEndpointCheck.Rejected
        return PushEndpointCheck.Ok(url = raw, label = label)
    }

    /** `null` for every host that is not on the fixed list (including IP literals and a trailing dot). */
    fun labelForHost(host: String): PushDeviceLabel? {
        EXACT_HOSTS[host]?.let { return it }
        if (!host.endsWith(WINDOWS_SUFFIX)) return null
        val prefix = host.removeSuffix(WINDOWS_SUFFIX)
        return if (HOST_LABELS.matches(prefix)) PushDeviceLabel.EDGE else null
    }

    /** The subscription keys of the browser: validated (a sanity check of the subscription), never stored. */
    fun validateKeys(
        p256dh: String,
        auth: String,
    ): Boolean {
        val publicKey = decode(value = p256dh, maxChars = 100) ?: return false
        val secret = decode(value = auth, maxChars = 30) ?: return false
        return publicKey.size == 65 && publicKey[0] == 0x04.toByte() && secret.size == 16
    }

    private fun decode(
        value: String,
        maxChars: Int,
    ): ByteArray? {
        if (value.length > maxChars) return null
        return runCatching { Base64.getUrlDecoder().decode(value) }.getOrNull()
    }
}
