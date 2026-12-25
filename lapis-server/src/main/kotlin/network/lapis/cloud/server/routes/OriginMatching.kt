package network.lapis.cloud.server.routes

import java.net.URI
import java.util.Locale

// V1.9.389 -- the ONE implementation of "does this claimed origin equal our canonical origin". Used by isSameOriginRequest,
// isStrictSameOriginFormPost and the same-origin guard, so no caller can drift into a laxer comparison.

/**
 * Parses the configured public base URL (`LAPIS_PUBLIC_BASE_URL`) into a canonical origin: http/https only, a host, no userinfo, no query,
 * no fragment, and no path beyond `/`. `null` when the value is unusable (the guard then refuses everything it protects).
 */
internal fun parseCanonicalOrigin(publicBaseUrl: String): URI? {
    val parsed = runCatching { URI(publicBaseUrl.trim()) }.getOrNull() ?: return null
    return parsed.takeIf { isPlainOrigin(it) }
}

/**
 * `true` iff [claimed] (an `Origin` or `Referer` value) names exactly [canonical]: same scheme and host (case-insensitive) and effective
 * port. Refuses `null`, userinfo, a path other than empty or `/`, a query or fragment, a non-http(s) scheme, and a trailing dot on the
 * host (a different host name for DNS purposes).
 */
internal fun matchesCanonicalOrigin(
    claimed: String,
    canonical: URI,
): Boolean {
    if (claimed == "null" || claimed.isBlank()) return false
    val parsed = runCatching { URI(claimed.trim()) }.getOrNull() ?: return false
    if (!isPlainOrigin(parsed)) return false
    return parsed.scheme.lowercase(Locale.ROOT) == canonical.scheme.lowercase(Locale.ROOT) &&
        parsed.host.lowercase(Locale.ROOT) == canonical.host.lowercase(Locale.ROOT) &&
        effectivePort(parsed) == effectivePort(canonical)
}

private fun isPlainOrigin(uri: URI): Boolean {
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return false
    if (uri.host.isNullOrEmpty() || uri.host.endsWith(".")) return false
    if (uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) return false
    val path = uri.rawPath
    return path.isNullOrEmpty() || path == "/"
}
