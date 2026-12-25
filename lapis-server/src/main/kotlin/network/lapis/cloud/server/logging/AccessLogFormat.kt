package network.lapis.cloud.server.logging

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import java.net.URLDecoder
import java.util.Locale

/**
 * V1.9.389 (SEC-10) -- the access-log line of the application: `<status>: <METHOD> - <masked path> in <ms>ms`. Ktor's default format logs
 * the full URI including the query, which carries ticket, cancellation and member-card codes and the OIDC `code`/`state`; several paths
 * carry a bearer-style token as a path segment. Neither may reach the log.
 */
internal object AccessLogFormat {
    /** Path prefixes whose remainder is a secret token (everything after the prefix is replaced). */
    val TOKEN_PATH_PREFIXES: List<String> =
        listOf("/m/c/", "/m/o/", "/public/member-photos/", "/public/chapter-crests/", "/api/video-overlays/")

    private const val MAX_PATH_LENGTH = 300
    private const val GENERIC_TOKEN_MIN_LENGTH = 20
    private val GENERIC_TOKEN = Regex("^[A-Za-z0-9_~.%-]{$GENERIC_TOKEN_MIN_LENGTH,}$")
    private val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val MULTI_SLASH = Regex("/{2,}")

    /** The query is never part of the result. */
    fun maskedPath(rawPath: String): String {
        val withoutQuery = rawPath.substringBefore('?').substringBefore('#')
        // Match on the decoded form (a percent-encoded prefix must not slip past), with dot segments resolved.
        val decoded = runCatching { URLDecoder.decode(withoutQuery.replace("+", "%2B"), Charsets.UTF_8) }.getOrDefault(withoutQuery)
        val segments = ArrayList<String>()
        for (segment in decoded.split('/')) {
            when (segment) {
                "." -> Unit
                ".." -> if (segments.size > 1) segments.removeAt(segments.size - 1)
                else -> segments += segment
            }
        }
        val collapsed = MULTI_SLASH.replace(segments.joinToString("/"), "/")
        val lower = collapsed.lowercase(Locale.ROOT)
        val prefix = TOKEN_PATH_PREFIXES.firstOrNull { lower.startsWith(it) }
        val masked =
            if (prefix != null) {
                collapsed.substring(0, prefix.length) + "***"
            } else {
                collapsed
                    .split('/')
                    .joinToString("/") { segment -> if (GENERIC_TOKEN.matches(segment) && !UUID.matches(segment)) "***" else segment }
            }
        return masked.filter { it.code >= 0x20 && it.code != 0x7f }.take(MAX_PATH_LENGTH)
    }

    fun line(call: ApplicationCall): String {
        val status = call.response.status()?.value ?: "Unhandled"
        return "$status: ${call.request.httpMethod.value} - ${maskedPath(call.request.path())} in ${call.processingTimeMillis()}ms"
    }
}
