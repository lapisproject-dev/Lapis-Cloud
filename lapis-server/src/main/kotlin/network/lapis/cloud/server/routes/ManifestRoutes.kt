package network.lapis.cloud.server.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Mirrors of the CSS tokens `--lapis-bg` and `--lapis-accent` of the light theme (a test compares them with theme.css). */
internal const val MANIFEST_BACKGROUND_COLOR = "#FFFFFF"
internal const val MANIFEST_THEME_COLOR = "#1E56C8"

private const val SHORT_NAME_CODEPOINTS = 12

/** At most [SHORT_NAME_CODEPOINTS] code points, so that a surrogate pair is never cut in half. */
internal fun manifestShortName(name: String): String {
    val trimmed = name.trim()
    if (trimmed.codePointCount(0, trimmed.length) <= SHORT_NAME_CODEPOINTS) return trimmed
    return trimmed.substring(0, trimmed.offsetByCodePoints(0, SHORT_NAME_CODEPOINTS)).trim()
}

internal fun webManifestJson(name: String): String =
    buildJsonObject {
        put("name", name)
        put("short_name", manifestShortName(name))
        // The application lives under /app (the root is the public landing page).
        put("start_url", "/app")
        put("scope", "/app")
        put("display", "standalone")
        put("theme_color", MANIFEST_THEME_COLOR)
        put("background_color", MANIFEST_BACKGROUND_COLOR)
        putJsonArray("icons") {
            addJsonObject {
                put("src", "/icon-192.png")
                put("sizes", "192x192")
                put("type", "image/png")
            }
            addJsonObject {
                put("src", "/icon-512.png")
                put("sizes", "512x512")
                put("type", "image/png")
            }
            addJsonObject {
                put("src", "/icon-maskable-512.png")
                put("sizes", "512x512")
                put("type", "image/png")
                put("purpose", "maskable")
            }
        }
    }.toString()

/** V1.9.396 -- the web app manifest, so that the application can be installed (the condition for push on iOS). No user input. */
internal fun Route.registerManifestRoute(name: String) {
    val body = webManifestJson(name)
    get("/manifest.webmanifest") {
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.respondText(body, ContentType.parse("application/manifest+json; charset=utf-8"))
    }
}
