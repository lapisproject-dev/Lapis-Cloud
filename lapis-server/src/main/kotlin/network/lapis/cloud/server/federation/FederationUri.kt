package network.lapis.cloud.server.federation

import network.lapis.cloud.shared.rpc.FederationRefusalCode
import java.net.IDN
import java.net.URI

/** A federation URI in its one canonical spelling; [hostUnicode] is set only when the host is internationalised (homograph display). */
internal data class NormalizedFederationUri(
    val value: String,
    val hostAscii: String,
    val hostUnicode: String?,
)

/**
 * V1.9.403 -- the canonical spelling of a federation URI an administrator types (and of a remote actor's own id, for comparison): `https`,
 * IDNA ASCII host in lower case without a trailing dot, no explicit port 443, no other port at all, no user information, no fragment, no query
 * (unless [allowQuery]), no trailing slash. IP literals are refused: a federation partner is named by a host name (TLS certificate, and the
 * address policy of [requireSafeFederationUrl] is about what the NAME resolves to). This is a pure text function: it never touches the network.
 */
internal object FederationUri {
    private const val HTTPS_PORT = 443
    private val NUMERIC_LABEL = Regex("""(\d+|0x[0-9a-f]*)""")

    fun normalize(
        raw: String,
        allowPath: Boolean,
        allowQuery: Boolean = false,
    ): NormalizedFederationUri {
        val trimmed = raw.trim()
        if (trimmed.length > MAX_FEDERATION_URL_LENGTH) refuse(FederationRefusalCode.TOO_LONG)
        val uri = runCatching { URI(trimmed) }.getOrElse { refuse() }
        if (!"https".equals(uri.scheme, ignoreCase = true)) refuse()
        val authority = uri.rawAuthority ?: refuse()
        if (authority.any { it == '@' || it == '%' || it == '[' }) refuse()
        val hostAscii = hostOf(authority)
        if (uri.rawFragment != null) refuse()
        val query = uri.rawQuery
        if (query != null && !allowQuery) refuse()
        val path = uri.rawPath.orEmpty().trimEnd('/')
        if (!allowPath && path.isNotEmpty()) refuse()
        val asciiTail = asciiTail(path = path, query = query)
        val value = "https://$hostAscii$asciiTail"
        if (value.length > MAX_FEDERATION_URL_LENGTH) refuse(FederationRefusalCode.TOO_LONG)
        val unicode = IDN.toUnicode(hostAscii).takeIf { it != hostAscii }
        return NormalizedFederationUri(value = value, hostAscii = hostAscii, hostUnicode = unicode)
    }

    /** [normalize] (path and query allowed) or `null`: for comparing and displaying rows that older versions stored unnormalised. */
    fun normalizeOrNull(raw: String): NormalizedFederationUri? =
        runCatching { normalize(raw = raw, allowPath = true, allowQuery = true) }.getOrNull()

    /** Host name in ASCII and, if internationalised, in Unicode, for display. A stored value that cannot be normalised keeps its raw host. */
    fun displayHosts(stored: String): Pair<String, String?> {
        val normalized = normalizeOrNull(stored)
        if (normalized != null) return normalized.hostAscii to normalized.hostUnicode
        return (runCatching { URI(stored).host }.getOrNull() ?: stored) to null
    }

    private fun hostOf(authority: String): String {
        val colon = authority.lastIndexOf(':')
        val host = if (colon < 0) authority else authority.substring(0, colon)
        if (colon >= 0) {
            val port = authority.substring(colon + 1)
            if (port.isNotEmpty() && port.toIntOrNull() != HTTPS_PORT) refuse()
        }
        val ascii =
            runCatching { IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES) }
                .getOrElse { refuse() }
                .lowercase()
                .removeSuffix(".")
        if (ascii.isEmpty() || NUMERIC_LABEL.matches(ascii.substringAfterLast('.'))) refuse()
        return ascii
    }

    private fun asciiTail(
        path: String,
        query: String?,
    ): String {
        val tail = path + (query?.let { "?$it" }.orEmpty())
        val prefix = "https://h"
        return runCatching { URI("$prefix$tail").toASCIIString().removePrefix(prefix) }.getOrElse { refuse() }
    }

    private fun refuse(reason: FederationRefusalCode = FederationRefusalCode.UNSAFE_URL): Nothing =
        throw UnsafeFederationUrlException(reason)
}
