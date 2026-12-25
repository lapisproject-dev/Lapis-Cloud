package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.PathSegmentOptionalParameterRouteSelector
import io.ktor.server.routing.PathSegmentParameterRouteSelector
import io.ktor.server.routing.PathSegmentTailcardRouteSelector
import io.ktor.server.routing.PathSegmentWildcardRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingPipelineCall
import network.lapis.cloud.server.security.SESSION_COOKIE_NAME
import java.net.URI

private val logger = KotlinLogging.logger {}

/** Body code of the guard's `403`. */
internal const val CROSS_ORIGIN_REFUSED_CODE = "CROSS_ORIGIN_REFUSED"

/** Why the guard refused a request; logged by name only, never the header values. */
internal enum class GuardRefusal { SEC_FETCH_SITE, ORIGIN_MISMATCH, ORIGIN_NULL, ORIGIN_MALFORMED, DUPLICATE_HEADER }

/** One write route: HTTP method plus the route template as [routeTemplate] renders it (`{name}` for a path parameter). */
internal data class RouteKey(
    val method: HttpMethod,
    val template: String,
)

/**
 * V1.9.389 -- the explicit, reasoned list of cookie-reachable write routes under `/api` or `/rpc` that the same-origin guard lets
 * through. Everything else under those two prefixes is protected. Each entry names why it is exempt and what protects it instead.
 */
internal object SameOriginExemptions {
    val ALL: Map<RouteKey, String> =
        mapOf(
            RouteKey(method = HttpMethod.Post, template = "/api/webhooks/paypal") to
                "Payment provider calls server-to-server; protected by signature verification.",
            RouteKey(method = HttpMethod.Post, template = "/api/webhooks/stripe") to
                "Payment provider calls server-to-server; protected by signature verification.",
            RouteKey(method = HttpMethod.Post, template = "/api/embed/v1/donation/checkout") to
                "Deliberately cross-origin (embed); protected by the CORS allowlist, reads no session cookie.",
            RouteKey(method = HttpMethod.Post, template = "/api/embed/v1/event/{slug}/registration") to
                "Deliberately cross-origin (embed); protected by the CORS allowlist, reads no session cookie.",
        )
}

private val WRITE_METHODS = setOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch, HttpMethod.Delete)

/** Renders the template of [node] by walking the selector chain (`/api/x/{id}`); method and other non-path selectors are skipped. */
internal fun routeTemplate(node: RoutingNode): String {
    val parts = ArrayList<String>()
    var current: RoutingNode? = node
    while (current != null) {
        when (val selector = current.selector) {
            is PathSegmentConstantRouteSelector -> parts += selector.value
            is PathSegmentParameterRouteSelector -> parts += "${selector.prefix.orEmpty()}{${selector.name}}${selector.suffix.orEmpty()}"
            is PathSegmentOptionalParameterRouteSelector -> parts += "{${selector.name}?}"
            is PathSegmentTailcardRouteSelector -> parts += "{${selector.name}...}"
            is PathSegmentWildcardRouteSelector -> parts += "*"
            else -> Unit
        }
        current = current.parent
    }
    return "/" + parts.asReversed().filter { it.isNotEmpty() }.joinToString("/")
}

/** `null` = the headers are acceptable for a cookie-authenticated write; otherwise the reason it is refused. */
internal fun sameOriginVerdict(
    headers: Headers,
    canonical: URI?,
): GuardRefusal? {
    val fetchSites = headers.getAll("Sec-Fetch-Site").orEmpty()
    val origins = headers.getAll(HttpHeaders.Origin).orEmpty()
    if (fetchSites.size > 1 || origins.size > 1) return GuardRefusal.DUPLICATE_HEADER
    val fetchSite = fetchSites.firstOrNull()
    if (fetchSite != null && fetchSite != "same-origin") return GuardRefusal.SEC_FETCH_SITE
    val origin = origins.firstOrNull() ?: return null
    if (origin == "null") return GuardRefusal.ORIGIN_NULL
    if (canonical == null) return GuardRefusal.ORIGIN_MISMATCH
    val parsed = runCatching { URI(origin.trim()) }.getOrNull() ?: return GuardRefusal.ORIGIN_MALFORMED
    if (parsed.scheme == null || parsed.host == null) return GuardRefusal.ORIGIN_MALFORMED
    return if (matchesCanonicalOrigin(claimed = origin, canonical = canonical)) null else GuardRefusal.ORIGIN_MISMATCH
}

internal class SameOriginGuardConfig {
    var canonicalOrigin: URI? = null
    var exemptions: Map<RouteKey, String> = SameOriginExemptions.ALL
}

/** `true` iff the caller authenticates with `Authorization: Bearer` and carries no session or auditor cookie (`extractSessionToken` prefers the cookie). */
internal fun isBearerOnlyRequest(call: ApplicationCall): Boolean {
    val authorization = call.request.headers[HttpHeaders.Authorization] ?: return false
    if (!authorization.startsWith("Bearer ", ignoreCase = true)) return false
    val cookies = call.request.cookies
    return cookies[SESSION_COOKIE_NAME].isNullOrBlank() && !call.carriesReviewerCookie()
}

/**
 * V1.9.389 -- CSRF defense for every cookie-authenticated write under `/api` and `/rpc` (SEC-04). A browser always sends `Sec-Fetch-Site`
 * and/or `Origin` on a cross-site write, so: `Sec-Fetch-Site` must be `same-origin` when present, `Origin` must equal the configured public
 * origin when present, and a request with neither header is a non-browser client (no victim cookie to abuse) and passes. Bearer-only
 * requests (the mobile app) pass. Routes the guard cannot resolve are refused (fail closed). Install it at the root of `routing { }`.
 */
internal val SameOriginGuard =
    createRouteScopedPlugin("LapisSameOriginGuard", ::SameOriginGuardConfig) {
        val canonical = pluginConfig.canonicalOrigin
        val exemptions = pluginConfig.exemptions
        onCall { call ->
            val method = call.request.local.method
            if (method !in WRITE_METHODS) return@onCall
            val node = (call as? RoutingPipelineCall)?.route
            val template = node?.let { routeTemplate(it) }
            if (template != null && !template.startsWith("/api/") && !template.startsWith("/rpc/")) return@onCall
            if (template != null && RouteKey(method = method, template = template) in exemptions) return@onCall
            val refusal =
                when {
                    template == null -> GuardRefusal.ORIGIN_MALFORMED
                    isBearerOnlyRequest(call) -> null
                    else -> sameOriginVerdict(headers = call.request.headers, canonical = canonical)
                }
            if (refusal != null) {
                logger.info { "Cross-origin write refused: ${method.value} ${template ?: "<unresolved>"} reason=${refusal.name}" }
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondText(
                    text = """{"code":"$CROSS_ORIGIN_REFUSED_CODE"}""",
                    contentType = ContentType.Application.Json,
                    status = HttpStatusCode.Forbidden,
                )
            }
        }
    }
