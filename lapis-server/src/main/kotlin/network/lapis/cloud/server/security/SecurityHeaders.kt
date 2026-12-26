package network.lapis.cloud.server.security

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.plugins.origin
import io.ktor.server.response.header
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

private val logger = KotlinLogging.logger {}

/**
 * V1.9.389 (SEC-07) -- baseline browser headers for EVERY response. A header is set only when the route has not set it itself, so the
 * embed pages, auth pages and `/pruefung` keep their stricter values.
 *
 * - `X-Content-Type-Options: nosniff`
 * - `Referrer-Policy: strict-origin-when-cross-origin` -- never a global `no-referrer`: form POSTs would then send `Origin: null`,
 *   which the same-origin guard rightly refuses.
 * - `Strict-Transport-Security: max-age=31536000` only over https (the proxy's `X-Forwarded-Proto` is honoured by `XForwardedHeaders`),
 *   deliberately without `includeSubDomains`/`preload`: sibling hosts may still be plain http.
 *
 * `Permissions-Policy` is deliberately NOT set: the SPA needs camera, microphone, display capture and fullscreen.
 */
internal val LapisSecurityHeaders =
    createApplicationPlugin("LapisSecurityHeaders") {
        onCallRespond { call, _ ->
            val headers = call.response.headers
            if (!headers.contains("X-Content-Type-Options")) headers.append("X-Content-Type-Options", "nosniff")
            if (!headers.contains("Referrer-Policy")) headers.append("Referrer-Policy", "strict-origin-when-cross-origin")
            if (call.request.origin.scheme == "https" && !headers.contains("Strict-Transport-Security")) {
                headers.append("Strict-Transport-Security", "max-age=31536000")
            }
        }
    }

/** The headers of the SPA shell: [enforced] is always sent as `Content-Security-Policy`; [reportOnly] (the full policy) while not [enforceFull]. */
internal data class ShellSecurityPolicy(
    val enforced: String,
    val reportOnly: String?,
    val enforceFull: Boolean,
)

/** Sets the CSP headers of the SPA shell: the enforced part, the optional report-only part, and `X-Frame-Options: DENY`. */
internal fun ApplicationCall.applyShellSecurityHeaders(policy: ShellSecurityPolicy) {
    response.header("Content-Security-Policy", policy.enforced)
    policy.reportOnly?.let { response.header("Content-Security-Policy-Report-Only", it) }
    response.header("X-Frame-Options", "DENY")
}

internal object ShellCsp {
    /** Directives that cannot break the app: the SPA is framed nowhere, uses no `<base>` and no plugins. */
    const val ALWAYS = "frame-ancestors 'none'; base-uri 'none'; object-src 'none'"

    private val SCRIPT_TAG = Regex("<script\\b([^>]*)>(.*?)</script\\s*>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val HTML_COMMENT = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val SRC_ATTR = Regex("\\bsrc\\s*=", RegexOption.IGNORE_CASE)
    private val TYPE_ATTR = Regex("\\btype\\s*=\\s*[\"']?([^\"'\\s>]*)", RegexOption.IGNORE_CASE)
    private val EXECUTABLE_TYPES = setOf("", "text/javascript", "application/javascript", "module")

    /** `'sha256-...'` source expressions for every executable inline `<script>` of [html] (a fresh digest per script). */
    fun inlineScriptHashes(html: String): List<String> =
        SCRIPT_TAG
            .findAll(HTML_COMMENT.replace(html, ""))
            .filter { match ->
                val attributes = match.groupValues[1]
                val body = match.groupValues[2]
                val type =
                    TYPE_ATTR
                        .find(attributes)
                        ?.groupValues
                        ?.get(1)
                        ?.lowercase(Locale.ROOT)
                        .orEmpty()
                body.isNotBlank() && !SRC_ATTR.containsMatchIn(attributes) && type in EXECUTABLE_TYPES
            }.map { match ->
                val digest = MessageDigest.getInstance("SHA-256").digest(match.groupValues[2].toByteArray(Charsets.UTF_8))
                "'sha256-${Base64.getEncoder().encodeToString(digest)}'"
            }.distinct()
            .toList()

    /**
     * The LiveKit signalling origin(s) for `connect-src`: `wss://host[:port]` plus its `https` twin (the SDK probes over https). The value is
     * re-serialised from parsed parts; anything containing `;`, `,`, quotes, whitespace, a path, userinfo or an unusable scheme is dropped.
     */
    fun livekitOrigins(livekitUrl: String?): List<String> {
        if (livekitUrl.isNullOrBlank()) return emptyList()
        val parsed = runCatching { URI(livekitUrl.trim()) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase(Locale.ROOT)
        val host = parsed?.host
        val path = parsed?.rawPath
        val clean =
            parsed != null &&
                host != null &&
                scheme in setOf("ws", "wss", "http", "https") &&
                parsed.userInfo == null &&
                (path.isNullOrEmpty() || path == "/") &&
                livekitUrl.none { it in ";,'\" \t\r\n" } &&
                host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' || it == '[' || it == ']' }
        if (!clean) {
            logger.warn { "LAPIS_LIVEKIT_URL is not usable as a CSP source and was left out of connect-src" }
            return emptyList()
        }
        val authority = host + if (parsed.port != -1) ":${parsed.port}" else ""
        val secure = scheme == "wss" || scheme == "https"
        return if (secure) listOf("wss://$authority", "https://$authority") else listOf("ws://$authority", "http://$authority")
    }

    fun build(
        livekitUrl: String?,
        scriptHashes: List<String>,
        enforceFull: Boolean,
    ): ShellSecurityPolicy {
        val connect = (listOf("'self'", "blob:") + livekitOrigins(livekitUrl)).joinToString(" ")
        val script = (listOf("'self'", "'wasm-unsafe-eval'") + scriptHashes).joinToString(" ")
        val full =
            listOf(
                "default-src 'self'",
                "script-src $script",
                "worker-src 'self' blob:",
                "manifest-src 'self'",
                "child-src 'self' blob:",
                "connect-src $connect",
                "img-src 'self' data: blob:",
                "media-src 'self' blob:",
                "font-src 'self' data:",
                "style-src 'self' 'unsafe-inline'",
                "frame-ancestors 'none'",
                "base-uri 'none'",
                "object-src 'none'",
                "form-action 'self'",
            ).joinToString("; ")
        return if (enforceFull) {
            ShellSecurityPolicy(enforced = full, reportOnly = null, enforceFull = true)
        } else {
            ShellSecurityPolicy(enforced = ALWAYS, reportOnly = full, enforceFull = false)
        }
    }
}
